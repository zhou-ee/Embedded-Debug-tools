//! ELF/DWARF 索引（移植原版 core/elf.py，pyelftools → gimli/object）。
//!
//! 提取：函数符号表（Thumb 位清除、demangle）、DWARF 行号表（双向索引）、
//! 全局/静态变量类型树（结构体成员、数组、指针、枚举，DW_OP_addr 绝对地址）。

mod dwarf;
mod types;

pub use types::*;

use object::{Object, ObjectSection, ObjectSymbol};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::path::Path;

#[derive(Debug, thiserror::Error)]
pub enum ElfError {
    #[error("io: {0}")]
    Io(#[from] std::io::Error),
    #[error("object: {0}")]
    Object(#[from] object::Error),
    #[error("gimli: {0}")]
    Gimli(#[from] gimli::Error),
}

pub struct ElfIndex {
    pub functions: Vec<FunctionInfo>,
    /// 顶层全局变量类型树
    pub variables: Vec<SymbolNode>,
    /// 已由 DWARF 确认为类静态数据成员的完整符号名，仅用于界面分组。
    pub static_members: Vec<String>,
    /// 代码段范围：[(start, end)]，供回溯与跳转判别
    pub code_ranges: Vec<(u64, u64)>,
    /// 有序 (addr, line_ref)，按地址二分
    line_rows: Vec<LineRow>,
    /// (小写路径, 行) → 地址；同键取最小地址
    file_line_index: HashMap<(String, u32), u64>,
    /// basename 备用索引
    basename_line_index: HashMap<(String, u32), u64>,
    /// 文件表
    files: Vec<String>,
    /// 展平的 (addr → 叶子节点 meta) 供裸地址反查类型
    flat_addr_index: Vec<(u64, FlatLeaf)>,
}

#[derive(Debug, Clone)]
pub(crate) struct LineRow {
    pub(crate) addr: u64,
    pub(crate) file_idx: u32,
    pub(crate) line: u32,
}

#[derive(Debug, Clone)]
struct FlatLeaf {
    type_name: String,
    size: u32,
    encoding: ValueEncoding,
}

impl ElfIndex {
    pub fn load(path: &Path) -> Result<Self, ElfError> {
        let data = std::fs::read(path)?;
        let file = object::File::parse(&*data)?;

        // ---- 函数符号 & 数据符号兜底（.symtab）----
        // Release（-Os -g0 / -O3 -DNDEBUG）或部分未带 -g 的编译单元缺少 DWARF 变量树，
        // 预先收集 .symtab 中 STT_OBJECT（SymbolKind::Data）作为兜底变量源。
        let mut functions = Vec::new();
        let mut symtab_vars = Vec::new();
        let mut read_only = dwarf::ReadOnlySymbols::new();
        for sym in file.symbols() {
            let raw_name = sym.name().unwrap_or("");
            if raw_name.is_empty() || raw_name.starts_with('$') {
                continue;
            }
            if sym.kind() == object::SymbolKind::Text && sym.size() > 0 {
                let name = demangle(raw_name);
                if is_internal_cpp_metadata(raw_name, &name) {
                    continue;
                }
                let start = sym.address() & !1;
                functions.push(FunctionInfo {
                    name,
                    raw_name: raw_name.to_string(),
                    start,
                    end: start + sym.size(),
                    file: None,
                    line: None,
                });
            } else if (sym.kind() == object::SymbolKind::Data
                || (sym.kind() == object::SymbolKind::Unknown && raw_name.starts_with("_Z")))
                && sym.size() > 0
                && sym.address() >= 0x1000
            {
                if raw_name.starts_with('.') {
                    continue;
                }
                let name = demangle(raw_name);
                if name.is_empty() || is_internal_cpp_metadata(raw_name, &name) {
                    continue;
                }
                if let Some(sec) = sym.section_index().and_then(|i| file.section_by_index(i).ok()) {
                    if sec.name().is_ok_and(is_non_variable_data_section) {
                        continue;
                    }
                    if sec.kind() == object::SectionKind::ReadOnlyData {
                        if let Ok(Some(bytes)) = sec.data_range(sym.address(), sym.size()) {
                            read_only.entry(name.clone()).or_default().push((sym.address(), bytes));
                        }
                    }
                }
                let size = sym.size().min(u32::MAX as u64) as u32;
                symtab_vars.push((name, sym.address(), size, sym.kind()));
            }
        }
        functions.sort_by_key(|f| f.start);

        // ---- DWARF ----
        let endian = if file.is_little_endian() {
            gimli::RunTimeEndian::Little
        } else {
            gimli::RunTimeEndian::Big
        };
        let load_section = |id: gimli::SectionId| -> Result<Cow<'_, [u8]>, gimli::Error> {
            Ok(file
                .section_by_name(id.name())
                .and_then(|s| s.uncompressed_data().ok())
                .unwrap_or(Cow::Borrowed(&[][..])))
        };
        let dwarf_sections = gimli::DwarfSections::load(&load_section)?;
        let dwarf = dwarf_sections.borrow(|section| gimli::EndianSlice::new(section, endian));

        let mut variables = Vec::new();
        let mut line_rows = Vec::new();
        let mut files: Vec<String> = Vec::new();
        let mut file_key_cache: HashMap<String, u32> = HashMap::new();
        let mut func_decls: HashMap<u64, (String, u32)> = HashMap::new();

        let static_names = dwarf::index_dwarf(
            &dwarf,
            &read_only,
            &mut variables,
            &mut func_decls,
            &mut line_rows,
            &mut files,
            &mut file_key_cache,
        )?;

        // 补充函数声明位置
        for f in &mut functions {
            if let Some((file, line)) = func_decls.get(&f.start) {
                f.file = Some(file.clone());
                f.line = Some(*line);
            }
        }

        // 排序 & 建索引
        line_rows.sort_by_key(|r| r.addr);
        let mut file_line_index = HashMap::new();
        let mut basename_line_index = HashMap::new();
        for row in &line_rows {
            let path = files
                .get(row.file_idx as usize)
                .cloned()
                .unwrap_or_default();
            let norm = normalize_path(&path);
            let key = (norm.clone(), row.line);
            file_line_index
                .entry(key)
                .and_modify(|a: &mut u64| {
                    if row.addr < *a {
                        *a = row.addr;
                    }
                })
                .or_insert(row.addr);
            if let Some(base) = norm.rsplit('\\').next() {
                let bkey = (base.to_string(), row.line);
                basename_line_index
                    .entry(bkey)
                    .and_modify(|a: &mut u64| {
                        if row.addr < *a {
                            *a = row.addr;
                        }
                    })
                    .or_insert(row.addr);
            }
        }

        // 变量按名称排序，地址 < 0x1000 的丢弃（对照原版）
        variables.retain(|v| v.address >= 0x1000);
        // 用 .symtab 数据符号补全 DWARF 未覆盖的变量（Release -g0 / 部分模块无调试信息）
        let mut seen: HashSet<(u64, String)> = variables
            .iter()
            .map(|v| (v.address, v.name.clone()))
            .collect();
        // GCC 的 DW_AT_name 常为短名，而 .symtab 含命名空间、模板和函数作用域。
        // 保留两种可用路径。只给同址、同大小、同末级标识符的别名复用 DWARF 布局。
        let layouts: HashMap<_, _> = variables
            .iter()
            .enumerate()
            .filter(|(_, v)| v.type_name != "unknown" && v.size > 0)
            .map(|(i, v)| ((v.address, v.size, v.name.clone()), i))
            .collect();
        for (name, address, size, kind) in symtab_vars {
            let layout = layouts.get(&(address, size, symbol_short_name(&name).to_owned()));
            // 部分 Arm GCC 的函数内静态对象标为 STT_NOTYPE，只有 DWARF 确认后才能加入。
            if layout.is_none() && kind != object::SymbolKind::Data {
                continue;
            }
            if !seen.insert((address, name.clone())) {
                continue;
            }
            if let Some(&i) = layout {
                let mut alias = variables[i].clone();
                alias.name = name;
                variables.push(alias);
                continue;
            }
            let (type_name, encoding) = match size {
                1 | 2 | 4 | 8 => (format!("uint{}_t (sym)", size * 8), ValueEncoding::Unsigned),
                _ => (format!("sym ({size}B)"), ValueEncoding::Composite),
            };
            variables.push(SymbolNode {
                name,
                type_name,
                address,
                size,
                encoding,
                is_pointer: false,
                pointee_size: 0,
                pointee_type: String::new(),
                pointee_encoding: ValueEncoding::Unsigned,
                enum_values: Vec::new(),
                members: Vec::new(),
                decl_file: None,
                decl_line: None,
            });
        }
        variables.sort_by_key(|a| a.name.to_lowercase());
        let static_members = variables.iter()
            .filter_map(|v| static_names.get(&v.name).cloned())
            .collect();

        // 展平地址索引
        let mut flat_addr_index = Vec::new();
        for var in &variables {
            flatten_leaves(var, &mut flat_addr_index);
        }
        flat_addr_index.sort_by_key(|(addr, _)| *addr);

        // 收集代码段范围（ELF Text 段 + 函数符号范围），合并重叠与邻接区间
        let mut raw_ranges = Vec::new();
        for sec in file.sections() {
            if sec.kind() == object::SectionKind::Text && sec.size() > 0 {
                let start = sec.address();
                raw_ranges.push((start, start + sec.size()));
            }
        }
        for f in &functions {
            raw_ranges.push((f.start, f.end));
        }
        raw_ranges.sort_by_key(|r| r.0);
        let mut code_ranges: Vec<(u64, u64)> = Vec::new();
        for (start, end) in raw_ranges {
            if let Some(last) = code_ranges.last_mut() {
                if start <= last.1 {
                    last.1 = last.1.max(end);
                    continue;
                }
            }
            code_ranges.push((start, end));
        }

        Ok(Self {
            functions,
            variables,
            static_members,
            code_ranges,
            line_rows,
            file_line_index,
            basename_line_index,
            files,
            flat_addr_index,
        })
    }

    /// 判断给定地址是否落在代码段（Text section 或已知函数符号）范围内。
    pub fn contains_code_addr(&self, addr: u64) -> bool {
        let addr = addr & !1;
        for (start, end) in &self.code_ranges {
            if addr >= *start && addr < *end {
                return true;
            }
        }
        self.function_at(addr).is_some()
    }

    /// file:line → 目标地址（先在精确规范路径的 40 行容差内搜索，未命中时再回退到同名 basename 搜索，
    /// 避免不同目录同名文件在容差范围内误下断点）。
    pub fn addr_for_line(&self, file: &str, line: u32) -> Option<(u64, u32)> {
        let norm = normalize_path(file);
        if let Some(addr) = self.file_line_index.get(&(norm.clone(), line)) {
            return Some((*addr, line));
        }
        for probe in line.saturating_add(1)..line.saturating_add(40) {
            if let Some(addr) = self.file_line_index.get(&(norm.clone(), probe)) {
                return Some((*addr, probe));
            }
        }
        let base = norm.rsplit(['\\', '/']).next().unwrap_or(&norm).to_string();
        if let Some(addr) = self.basename_line_index.get(&(base.clone(), line)) {
            return Some((*addr, line));
        }
        // 向后寻找最近可断点行（饱和加法：u32::MAX 附近的畸形行号不再 panic/回绕）
        for probe in line.saturating_add(1)..line.saturating_add(40) {
            if let Some(addr) = self.basename_line_index.get(&(base.clone(), probe)) {
                return Some((*addr, probe));
            }
        }
        None
    }

    /// 地址 → (文件, 行)。容差 0x2000（对照原版 get_line_by_pc）。
    pub fn line_for_addr(&self, addr: u64) -> Option<(String, u32)> {
        let addr = addr & !1;
        let idx = self
            .line_rows
            .partition_point(|r| r.addr <= addr)
            .checked_sub(1)?;
        let row = &self.line_rows[idx];
        if addr - row.addr >= 0x2000 {
            return None;
        }
        let file = self.files.get(row.file_idx as usize)?.clone();
        Some((file, row.line))
    }

    /// PC 所在函数。
    pub fn function_at(&self, addr: u64) -> Option<&FunctionInfo> {
        let addr = addr & !1;
        let idx = self
            .functions
            .partition_point(|f| f.start <= addr)
            .checked_sub(1)?;
        let f = &self.functions[idx];
        (addr < f.end).then_some(f)
    }

    /// 当前地址之后的下一源码行地址（同函数内，供 step-over；跳过同一源码行的连续多条行表条目）。
    pub fn next_line_addr_after(&self, addr: u64) -> Option<u64> {
        let addr = addr & !1;
        let func = self.function_at(addr);
        let cur_loc = self
            .line_rows
            .partition_point(|r| r.addr <= addr)
            .checked_sub(1)
            .map(|i| (self.line_rows[i].file_idx, self.line_rows[i].line));
        let start = self.line_rows.partition_point(|r| r.addr <= addr);
        for row in &self.line_rows[start..] {
            if let Some(f) = func {
                if row.addr >= f.end {
                    return None;
                }
            }
            if row.addr > addr && cur_loc != Some((row.file_idx, row.line)) {
                return Some(row.addr);
            }
        }
        None
    }

    /// 裸地址反查类型（member 级别索引）。
    pub fn type_at_addr(&self, addr: u64) -> Option<(String, u32, ValueEncoding)> {
        let idx = self
            .flat_addr_index
            .partition_point(|(a, _)| *a <= addr)
            .checked_sub(1)?;
        let (leaf_addr, leaf) = &self.flat_addr_index[idx];
        if *leaf_addr == addr {
            Some((leaf.type_name.clone(), leaf.size, leaf.encoding))
        } else {
            None
        }
    }

    /// Resolve ELF layout using live target pointers. Children below a pointer
    /// contain offsets; only a target read can turn those into real addresses.
    pub fn resolve_member_chain_runtime<F>(
        &self,
        expr: &str,
        mut read_pointer: F,
    ) -> Result<Option<SymbolNode>, String>
    where
        F: FnMut(u64) -> Result<u64, String>,
    {
        let trimmed = expr.trim();
        let deref_count = trimmed.bytes().take_while(|&b| b == b'*').count();
        let normalized = trimmed[deref_count..]
            .replace("->", ".")
            .replace('[', ".")
            .replace(']', "");
        let parts: Vec<&str> = normalized.split('.').filter(|s| !s.is_empty()).collect();
        if parts.is_empty() || parts.len() > 64 {
            return Ok(None);
        }
        let mut root = None;
        let mut consumed = 0;
        for take in (1..=parts.len()).rev() {
            if let Some(node) = self
                .variables
                .iter()
                .find(|v| v.name == parts[..take].join("."))
            {
                root = Some(node);
                consumed = take;
                break;
            }
        }
        let Some(mut node) = root else {
            return Ok(None);
        };
        let mut base = 0u64;
        for part in &parts[consumed..] {
            if node.is_pointer {
                let Some(addr) = base.checked_add(node.address) else {
                    return Ok(None);
                };
                base = read_pointer(addr)?;
                if !(0x1000..=u64::from(u32::MAX)).contains(&base) {
                    return Ok(None);
                }
            }
            let Some(child) = find_child_member(node, part) else {
                return Ok(None);
            };
            node = child;
        }
        let mut resolved = node.clone();
        for _ in 0..deref_count {
            if !resolved.is_pointer {
                return Ok(None);
            }
            let ptr_addr = base
                .checked_add(resolved.address)
                .ok_or("pointer address overflow")?;
            base = read_pointer(ptr_addr)?;
            if !(0x1000..=u64::from(u32::MAX)).contains(&base) || resolved.pointee_size == 0 {
                return Ok(None);
            }
            resolved.address = 0;
            resolved.size = resolved.pointee_size;
            resolved.encoding = resolved.pointee_encoding;
            if !resolved.pointee_type.is_empty() {
                resolved.type_name = resolved.pointee_type.clone();
            }
            resolved.is_pointer = resolved.pointee_encoding == ValueEncoding::Pointer;
            resolved.pointee_size = 0;
            resolved.pointee_type.clear();
            resolved.pointee_encoding = ValueEncoding::Unsigned;
        }
        let Some(address) = base.checked_add(resolved.address) else {
            return Ok(None);
        };
        if address < 0x1000
            || resolved.size == 0
            || address
                .checked_add(u64::from(resolved.size))
                .is_none_or(|end| end > 0x1_0000_0000)
        {
            return Ok(None);
        }
        if base != 0 {
            crate::dwarf::rebase_addresses(&mut resolved, base);
        } else {
            resolved.address = address;
        }
        Ok(Some(resolved))
    }

    /// 按名称查找顶层变量或成员链（a.b.c 或 ptr->member 或 arr[0]，主机解析）。
    pub fn resolve_member_chain(&self, expr: &str) -> Option<SymbolNode> {
        let normalized = expr.replace("->", ".").replace('[', ".").replace(']', "");
        let parts: Vec<&str> = normalized.split('.').filter(|s| !s.is_empty()).collect();
        if parts.is_empty() {
            return None;
        }
        // 最长前缀匹配根符号（原版行为：符号名本身可能含 :: 等）
        let mut root: Option<&SymbolNode> = None;
        let mut consumed = 0;
        for take in (1..=parts.len()).rev() {
            let candidate = parts[..take].join(".");
            if let Some(v) = self.variables.iter().find(|v| v.name == candidate) {
                root = Some(v);
                consumed = take;
                break;
            }
        }
        let mut node = root?;
        for part in &parts[consumed..] {
            node = find_child_member(node, part)?;
        }
        Some(node.clone())
    }
}

fn symbol_short_name(name: &str) -> &str {
    let leaf = name.rsplit("::").next().unwrap_or(name);
    // GCC 给 C 函数内的静态变量附加 .0、.1 等后缀。
    match leaf.rsplit_once('.') {
        Some((stem, n)) if !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()) => stem,
        _ => leaf,
    }
}

fn is_internal_cpp_metadata(raw_name: &str, demangled: &str) -> bool {
    raw_name.starts_with("_ZTV")
        || raw_name.starts_with("_ZTT")
        || raw_name.starts_with("_ZTI")
        || raw_name.starts_with("_ZTS")
        || raw_name.starts_with("_ZGV")
        || demangled.starts_with("guard variable")
        || demangled.starts_with("vtable for")
        || demangled.starts_with("typeinfo")
        || demangled.starts_with("{vtable(")
        || demangled.starts_with("{typeinfo")
}

fn is_non_variable_data_section(sec_name: &str) -> bool {
    matches!(
        sec_name,
        ".init_array"
            | ".fini_array"
            | ".preinit_array"
            | ".ARM.exidx"
            | ".ARM.extab"
            | ".eh_frame"
            | ".tdata"
            | ".tbss"
            | ".comment"
    ) || sec_name.starts_with(".note")
        || sec_name.starts_with(".debug")
}

fn find_child_member<'a>(node: &'a SymbolNode, name: &str) -> Option<&'a SymbolNode> {
    lookup_member(node, name).ok().flatten()
}

// 直接成员优先。旧的平铺表达式仍可穿透基类，但多个基类的同名成员不能任选其一。
fn lookup_member<'a>(node: &'a SymbolNode, name: &str) -> Result<Option<&'a SymbolNode>, ()> {
    let bracketed = if !name.starts_with('[') && name.chars().all(|c| c.is_ascii_digit()) {
        Some(format!("[{name}]"))
    } else {
        None
    };
    let unbracketed = if name.starts_with('[') && name.ends_with(']') {
        Some(&name[1..name.len() - 1])
    } else {
        None
    };

    if let Some(m) = node.members.iter().find(|m| {
        m.name == name
            || bracketed.as_deref() == Some(m.name.as_str())
            || unbracketed == Some(m.name.as_str())
    }) {
        return Ok(Some(m));
    }
    let mut result = None;
    for m in &node.members {
        if !m.is_pointer
            && (matches!(m.name.as_str(), "" | "<anon>" | "anon") || m.name.starts_with("<base:"))
        {
            if let Some(found) = lookup_member(m, name)? {
                if result.replace(found).is_some() {
                    return Err(());
                }
            }
        }
    }
    Ok(result)
}

fn flatten_leaves(node: &SymbolNode, out: &mut Vec<(u64, FlatLeaf)>) {
    if node.is_pointer || node.members.is_empty() {
        if node.address > 0 && node.size > 0 {
            out.push((
                node.address,
                FlatLeaf {
                    type_name: node.type_name.clone(),
                    size: node.size,
                    encoding: node.encoding,
                },
            ));
        }
    } else {
        for m in &node.members {
            flatten_leaves(m, out);
        }
    }
}

/// 词法级路径解析：按平台及路径格式统一分隔符并消解 `..`/`.`（保留大小写）。
/// - Windows 盘符/相对路径使用 `\`，纯 POSIX 绝对路径（以 `/` 开头）保留 `/`；
/// - Linux/macOS 统一使用 `/`，避免跨平台源码跳转失效。
pub fn lexical_resolve(p: &str) -> String {
    let use_backslash = cfg!(windows) && !p.starts_with('/');
    let sep = if use_backslash { "\\" } else { "/" };
    let mut parts: Vec<&str> = Vec::new();
    for comp in p.split(['/', '\\']) {
        match comp {
            "" | "." => {
                if parts.is_empty() && comp.is_empty() {
                    parts.push(comp);
                }
            }
            ".." => {
                if matches!(parts.last(), Some(&last) if !last.is_empty() && last != ".." && !last.ends_with(':')) {
                    parts.pop();
                } else if !matches!(parts.last(), Some(&"")) {
                    parts.push("..");
                }
            }
            other => parts.push(other),
        }
    }
    if parts.len() == 1 && parts[0].is_empty() {
        return sep.to_string();
    }
    parts.join(sep)
}

/// 路径规范化（索引键）：词法解析 + 小写化。
pub fn normalize_path(p: &str) -> String {
    lexical_resolve(p).to_lowercase()
}

/// 仅剥离成对的 `[abi:...]` 标签（如 `[abi:cxx11]`），保留其后的命名空间与成员名防止符号碰撞。
fn strip_abi_tags(mut s: String) -> String {
    while let Some(start) = s.find("[abi:") {
        if let Some(rel_end) = s[start..].find(']') {
            s.replace_range(start..=start + rel_end, "");
        } else {
            break;
        }
    }
    s.trim_end().to_string()
}

pub fn demangle(name: &str) -> String {
    if name.starts_with("_Z") {
        if let Ok(sym) = cpp_demangle::Symbol::new(name) {
            return strip_abi_tags(sym.to_string());
        }
    }
    name.to_string()
}

#[cfg(test)]
mod path_tests {
    use super::{lexical_resolve, normalize_path};

    #[test]
    fn resolves_dotdot() {
        assert_eq!(
            normalize_path("E:/proj/cmake/stm32cubemx/../../Drivers/x.h"),
            r"e:\proj\drivers\x.h"
        );
        assert_eq!(normalize_path(r"D:\A B\src\.\main.c"), r"d:\a b\src\main.c");
        assert_eq!(normalize_path("Core/Src/main.c"), r"core\src\main.c");
    }

    #[test]
    fn lexical_keeps_case() {
        assert_eq!(
            lexical_resolve("E:/Proj/cmake/../Core/Src/Main.c"),
            r"E:\Proj\Core\Src\Main.c"
        );
        // POSIX 绝对路径（如 Linux/macOS 或 WSL 编译产物）保留 '/' 分隔符
        assert_eq!(
            lexical_resolve("/home/dev/proj/cmake/../src/Main.c"),
            "/home/dev/proj/src/Main.c"
        );
    }

    #[test]
    fn strip_abi_tags_preserves_suffix_and_line_lookups_prefer_exact_path() {
        assert_eq!(
            super::strip_abi_tags("ns::Box[abi:cxx11]::member".into()),
            "ns::Box::member"
        );
        assert_eq!(
            super::strip_abi_tags("std::string[abi:cxx11]".into()),
            "std::string"
        );

        let mut file_line_index = std::collections::HashMap::new();
        let mut basename_line_index = std::collections::HashMap::new();
        let norm_a = normalize_path("E:/proj/a/main.c");
        let norm_b = normalize_path("E:/proj/b/main.c");
        file_line_index.insert((norm_a.clone(), 12), 0x0800_0100);
        file_line_index.insert((norm_b.clone(), 10), 0x0800_0200);
        basename_line_index.insert(("main.c".to_string(), 10), 0x0800_0200);
        let index = super::ElfIndex {
            functions: vec![super::FunctionInfo {
                name: "f".into(),
                raw_name: "f".into(),
                start: 0x0800_0100,
                end: 0x0800_0120,
                file: Some(norm_a.clone()),
                line: Some(10),
            }],
            variables: vec![],
            static_members: vec![],
            code_ranges: vec![(0x0800_0100, 0x0800_0120)],
            line_rows: vec![
                super::LineRow { addr: 0x0800_0100, file_idx: 0, line: 10 },
                super::LineRow { addr: 0x0800_0104, file_idx: 0, line: 10 },
                super::LineRow { addr: 0x0800_0108, file_idx: 0, line: 11 },
            ],
            file_line_index,
            basename_line_index,
            files: vec![norm_a],
            flat_addr_index: vec![],
        };
        // 精确路径在 40 行容差内命中第 12 行，不得被另一个同名文件 b/main.c:10 抢占
        assert_eq!(index.addr_for_line("E:/proj/a/main.c", 10), Some((0x0800_0100, 12)));
        // next_line_addr_after 跳过同行条目 0x0800_0104，落到第 11 行 0x0800_0108
        assert_eq!(index.next_line_addr_after(0x0800_0100), Some(0x0800_0108));
    }

    #[test]
    fn test_contains_code_addr() {
        let index = super::ElfIndex {
            functions: vec![],
            variables: vec![],
            static_members: vec![],
            code_ranges: vec![(0x0800_0000, 0x0804_0000), (0x2000_0000, 0x2000_1000)],
            line_rows: vec![],
            file_line_index: std::collections::HashMap::new(),
            basename_line_index: std::collections::HashMap::new(),
            files: vec![],
            flat_addr_index: vec![],
        };

        // Flash 代码段 (包含 Thumb LSB 清除)
        assert!(index.contains_code_addr(0x0800_0000));
        assert!(index.contains_code_addr(0x0800_0001));
        assert!(index.contains_code_addr(0x0803_FFFE));
        assert!(!index.contains_code_addr(0x0804_0000));

        // RAM 执行代码段
        assert!(index.contains_code_addr(0x2000_0001));
        assert!(index.contains_code_addr(0x2000_0500));
        assert!(!index.contains_code_addr(0x2000_1000));

        // 外部范围
        assert!(!index.contains_code_addr(0x0000_0000));
        assert!(!index.contains_code_addr(0x1FFF_0000));
    }

    #[test]
    fn test_resolve_member_chain() {
        use crate::types::{SymbolNode, ValueEncoding};

        let make_leaf = |name: &str, type_name: &str, addr: u64, size: u32| SymbolNode {
            name: name.to_string(),
            type_name: type_name.to_string(),
            address: addr,
            size,
            encoding: ValueEncoding::Unsigned,
            is_pointer: false,
            pointee_size: 0,
            pointee_type: String::new(),
            pointee_encoding: ValueEncoding::Unsigned,
            enum_values: vec![],
            members: vec![],
            decl_file: None,
            decl_line: None,
        };

        let var = SymbolNode {
            name: "g_motor".to_string(),
            type_name: "MotorState".to_string(),
            address: 0x2000_0000,
            size: 32,
            encoding: ValueEncoding::Composite,
            is_pointer: false,
            pointee_size: 0,
            pointee_type: String::new(),
            pointee_encoding: ValueEncoding::Unsigned,
            enum_values: vec![],
            members: vec![
                make_leaf("run_ms", "uint32_t", 0x2000_0000, 4),
                SymbolNode {
                    name: "position".to_string(),
                    type_name: "Point".to_string(),
                    address: 0x2000_0004,
                    size: 8,
                    encoding: ValueEncoding::Composite,
                    is_pointer: false,
                    pointee_size: 0,
                    pointee_type: String::new(),
                    pointee_encoding: ValueEncoding::Unsigned,
                    enum_values: vec![],
                    members: vec![
                        make_leaf("x", "float", 0x2000_0004, 4),
                        make_leaf("y", "float", 0x2000_0008, 4),
                    ],
                    decl_file: None,
                    decl_line: None,
                },
                SymbolNode {
                    name: "raw".to_string(),
                    type_name: "int16_t[4]".to_string(),
                    address: 0x2000_000c,
                    size: 8,
                    encoding: ValueEncoding::Composite,
                    is_pointer: false,
                    pointee_size: 0,
                    pointee_type: String::new(),
                    pointee_encoding: ValueEncoding::Unsigned,
                    enum_values: vec![],
                    members: vec![
                        make_leaf("[0]", "int16_t", 0x2000_000c, 2),
                        make_leaf("[1]", "int16_t", 0x2000_000e, 2),
                    ],
                    decl_file: None,
                    decl_line: None,
                },
                SymbolNode {
                    name: "<anon>".to_string(),
                    type_name: "union".to_string(),
                    address: 0x2000_0014,
                    size: 4,
                    encoding: ValueEncoding::Composite,
                    is_pointer: false,
                    pointee_size: 0,
                    pointee_type: String::new(),
                    pointee_encoding: ValueEncoding::Unsigned,
                    enum_values: vec![],
                    members: vec![make_leaf("flag", "uint32_t", 0x2000_0014, 4)],
                    decl_file: None,
                    decl_line: None,
                },
            ],
            decl_file: None,
            decl_line: None,
        };

        let ptr_var = SymbolNode {
            name: "wl_chassis_ptr".to_string(),
            type_name: "wl_chassis_t *".to_string(),
            address: 0x2000_1000,
            size: 4,
            encoding: ValueEncoding::Pointer,
            is_pointer: true,
            pointee_size: 100,
            pointee_type: "wl_chassis_t".to_string(),
            pointee_encoding: ValueEncoding::Composite,
            enum_values: vec![],
            members: vec![SymbolNode {
                members: vec![make_leaf("_head", "uint8_t", 0x0000_0010, 1)],
                encoding: ValueEncoding::Composite,
                ..make_leaf("<base:app::Queue<int>>", "app::Queue<int>", 8, 12)
            }],
            decl_file: None,
            decl_line: None,
        };

        let index = super::ElfIndex {
            functions: vec![],
            variables: vec![var, ptr_var],
            static_members: vec![],
            code_ranges: vec![],
            line_rows: vec![],
            file_line_index: std::collections::HashMap::new(),
            basename_line_index: std::collections::HashMap::new(),
            files: vec![],
            flat_addr_index: vec![],
        };

        // 1. 基本字段解析
        let run_ms = index
            .resolve_member_chain("g_motor.run_ms")
            .expect("find run_ms");
        assert_eq!(run_ms.address, 0x2000_0000);
        assert_eq!(run_ms.type_name, "uint32_t");

        // 2. 嵌套结构体字段解析
        let pos_x = index
            .resolve_member_chain("g_motor.position.x")
            .expect("find position.x");
        assert_eq!(pos_x.address, 0x2000_0004);
        assert_eq!(pos_x.type_name, "float");

        // 3. 数组索引解析：raw[0] 与 raw[1]
        let raw_0 = index
            .resolve_member_chain("g_motor.raw[0]")
            .expect("find raw[0]");
        assert_eq!(raw_0.address, 0x2000_000c);
        assert_eq!(raw_0.type_name, "int16_t");

        let raw_1 = index
            .resolve_member_chain("g_motor.raw[1]")
            .expect("find raw[1]");
        assert_eq!(raw_1.address, 0x2000_000e);

        // 4. 匿名 union 穿透
        let flag = index
            .resolve_member_chain("g_motor.flag")
            .expect("find flag through anon");
        assert_eq!(flag.address, 0x2000_0014);

        // 5. 指针解引用与箭头操作符
        let head_arrow = index
            .resolve_member_chain("wl_chassis_ptr->_head")
            .expect("find ptr->_head");
        assert_eq!(head_arrow.address, 0x0000_0010);
        let head_dot = index
            .resolve_member_chain("wl_chassis_ptr._head")
            .expect("find ptr._head");
        assert_eq!(head_dot.address, 0x0000_0010);
        let live = index
            .resolve_member_chain_runtime("wl_chassis_ptr->_head", |addr| {
                assert_eq!(addr, 0x20001000);
                Ok(0x20003000)
            })
            .unwrap()
            .unwrap();
        assert_eq!(live.address, 0x20003010);
        let explicit = index
            .resolve_member_chain_runtime("wl_chassis_ptr-><base:app::Queue<int>>._head", |_| {
                Ok(0x20003000)
            })
            .unwrap()
            .unwrap();
        assert_eq!(explicit, live);
        assert!(index
            .resolve_member_chain_runtime("wl_chassis_ptr->_head", |_| Ok(0))
            .unwrap()
            .is_none());
        assert!(index
            .resolve_member_chain_runtime(
                "wl_chassis_ptr->_head",
                |_| Err("USB read failed".into())
            )
            .is_err());
        let scalar = index
            .resolve_member_chain_runtime("g_motor.raw[1]", |_| {
                panic!("non-pointer needs no target read")
            })
            .unwrap()
            .unwrap();
        assert_eq!(scalar.address, 0x2000000e);

        // 6. *ptr 解引用应更新 type_name 并重定基所有非指针子成员，且拒绝非指针或超深解引用
        let deref = index
            .resolve_member_chain_runtime("*wl_chassis_ptr", |addr| {
                assert_eq!(addr, 0x20001000);
                Ok(0x20003000)
            })
            .unwrap()
            .unwrap();
        assert_eq!(deref.address, 0x20003000);
        assert_eq!(deref.type_name, "wl_chassis_t");
        assert!(!deref.is_pointer);
        assert_eq!(deref.members.len(), 1);
        assert_eq!(deref.members[0].address, 0x20003008);
        assert_eq!(deref.members[0].members[0].address, 0x20003010);

        assert!(index
            .resolve_member_chain_runtime("*g_motor.run_ms", |_| {
                panic!("non-pointer deref should not read target")
            })
            .unwrap()
            .is_none());
        assert!(index
            .resolve_member_chain_runtime("**wl_chassis_ptr", |_| Ok(0x20003000))
            .unwrap()
            .is_none());
    }

    #[test]
    fn test_g4_tool_test_array_offsets() {
        let elf_path = std::env::var("TEST_ELF_PATH")
            .unwrap_or_else(|_| r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf".to_string());
        if !std::path::Path::new(&elf_path).exists() {
            return;
        }
        let index = crate::ElfIndex::load(std::path::Path::new(&elf_path)).expect("parse elf");
        let d0 = index.resolve_member_chain("g_chassis_ptr._ctx.data[0].vx");
        let d1 = index.resolve_member_chain("g_chassis_ptr._ctx.data[1].vx");
        if let (Some(n0), Some(n1)) = (d0, d1) {
            assert_eq!(n0.address, 104);
            assert_eq!(n1.address, 124);
            assert_ne!(
                n0.address, n1.address,
                "Array elements vx must have different offsets/addresses!"
            );
        } else {
            panic!("Could not resolve g_chassis_ptr._ctx.data[0].vx or [1].vx");
        }

        // 全局结构体数组成员测试（非指针变量直接使用绝对物理地址）
        let a0 = index.resolve_member_chain("g_ctx_alias.data[0].vx");
        let a1 = index.resolve_member_chain("g_ctx_alias.data[1].vx");
        if let (Some(n0), Some(n1)) = (a0, a1) {
            assert_ne!(
                n0.address, n1.address,
                "Global array elements vx must have different physical addresses!"
            );
            assert_eq!(n1.address - n0.address, 20); // 每个 wl_chassis_data_ctx_t 大小为 20 字节
        } else {
            panic!("Could not resolve g_ctx_alias.data[0].vx or [1].vx");
        }
    }

    #[test]
    fn loads_symtab_data_symbols_without_dwarf() {
        fn push_u16(buf: &mut Vec<u8>, v: u16) {
            buf.extend_from_slice(&v.to_le_bytes());
        }
        fn push_u32(buf: &mut Vec<u8>, v: u32) {
            buf.extend_from_slice(&v.to_le_bytes());
        }
        fn add_str(tab: &mut Vec<u8>, s: &str) -> u32 {
            let off = tab.len() as u32;
            tab.extend_from_slice(s.as_bytes());
            tab.push(0);
            off
        }
        fn push_sym(buf: &mut Vec<u8>, name: u32, value: u32, size: u32, info: u8, shndx: u16) {
            push_u32(buf, name);
            push_u32(buf, value);
            push_u32(buf, size);
            buf.push(info);
            buf.push(0);
            push_u16(buf, shndx);
        }
        #[allow(clippy::too_many_arguments)]
        fn push_shdr(
            buf: &mut Vec<u8>,
            name: u32,
            sh_type: u32,
            flags: u32,
            addr: u32,
            offset: u32,
            size: u32,
            link: u32,
            entsize: u32,
        ) {
            push_u32(buf, name);
            push_u32(buf, sh_type);
            push_u32(buf, flags);
            push_u32(buf, addr);
            push_u32(buf, offset);
            push_u32(buf, size);
            push_u32(buf, link);
            push_u32(buf, 0);
            push_u32(buf, 4);
            push_u32(buf, entsize);
        }

        let mut strtab = vec![0u8];
        let s_main = add_str(&mut strtab, "main");
        let s_cnt = add_str(&mut strtab, "g_counter");
        let s_foo = add_str(&mut strtab, "_ZN2ns5g_fooE");
        let s_map = add_str(&mut strtab, "$d");
        let s_init = add_str(&mut strtab, "__init_entry");
        let s_vtable = add_str(&mut strtab, "_ZTV3Foo");

        let mut shstrtab = vec![0u8];
        let n_text = add_str(&mut shstrtab, ".text");
        let n_data = add_str(&mut shstrtab, ".data");
        let n_init = add_str(&mut shstrtab, ".init_array");
        let n_sym = add_str(&mut shstrtab, ".symtab");
        let n_str = add_str(&mut shstrtab, ".strtab");
        let n_shstr = add_str(&mut shstrtab, ".shstrtab");

        let mut symtab = Vec::new();
        push_sym(&mut symtab, 0, 0, 0, 0, 0);
        // STT_FUNC=2, STT_OBJECT=1, STB_GLOBAL=1 => info=(1<<4)|kind
        push_sym(&mut symtab, s_main, 0x0800_0000, 0x20, (1 << 4) | 2, 1);
        push_sym(&mut symtab, s_cnt, 0x2000_0000, 4, (1 << 4) | 1, 2);
        push_sym(&mut symtab, s_foo, 0x2000_0004, 12, (1 << 4) | 1, 2);
        push_sym(&mut symtab, s_map, 0x2000_0010, 4, (1 << 4) | 1, 2);
        push_sym(&mut symtab, s_init, 0x0800_1000, 4, (1 << 4) | 1, 3);
        push_sym(&mut symtab, s_vtable, 0x2000_0014, 8, (1 << 4) | 1, 2);

        let mut elf = Vec::new();
        // ELF32 header (52 bytes); shoff will be patched
        elf.extend_from_slice(&[0x7F, b'E', b'L', b'F', 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
        push_u16(&mut elf, 2); // ET_EXEC
        push_u16(&mut elf, 40); // EM_ARM
        push_u32(&mut elf, 1); // EV_CURRENT
        push_u32(&mut elf, 0x0800_0000); // e_entry
        push_u32(&mut elf, 0); // e_phoff
        let shoff_pos = elf.len();
        push_u32(&mut elf, 0); // e_shoff placeholder
        push_u32(&mut elf, 0); // e_flags
        push_u16(&mut elf, 52); // e_ehsize
        push_u16(&mut elf, 0); // e_phentsize
        push_u16(&mut elf, 0); // e_phnum
        push_u16(&mut elf, 40); // e_shentsize
        push_u16(&mut elf, 7); // e_shnum
        push_u16(&mut elf, 6); // e_shstrndx

        let text_off = elf.len() as u32;
        elf.resize(elf.len() + 0x20, 0);
        let data_off = elf.len() as u32;
        elf.resize(elf.len() + 0x20, 0);
        let init_off = elf.len() as u32;
        elf.resize(elf.len() + 4, 0);
        while elf.len() % 4 != 0 {
            elf.push(0);
        }
        let sym_off = elf.len() as u32;
        elf.extend_from_slice(&symtab);
        let str_off = elf.len() as u32;
        elf.extend_from_slice(&strtab);
        let shstr_off = elf.len() as u32;
        elf.extend_from_slice(&shstrtab);
        while elf.len() % 4 != 0 {
            elf.push(0);
        }
        let shoff = elf.len() as u32;
        elf[shoff_pos..shoff_pos + 4].copy_from_slice(&shoff.to_le_bytes());

        // 0: NULL
        push_shdr(&mut elf, 0, 0, 0, 0, 0, 0, 0, 0);
        // 1: .text (SHT_PROGBITS=1, SHF_ALLOC|SHF_EXECINSTR=6)
        push_shdr(&mut elf, n_text, 1, 6, 0x0800_0000, text_off, 0x20, 0, 0);
        // 2: .data (SHT_PROGBITS=1, SHF_WRITE|SHF_ALLOC=3)
        push_shdr(&mut elf, n_data, 1, 3, 0x2000_0000, data_off, 0x20, 0, 0);
        // 3: .init_array (SHT_INIT_ARRAY=14, SHF_WRITE|SHF_ALLOC=3)
        push_shdr(&mut elf, n_init, 14, 3, 0x0800_1000, init_off, 4, 0, 4);
        // 4: .symtab (SHT_SYMTAB=2, link=5)
        push_shdr(&mut elf, n_sym, 2, 0, 0, sym_off, symtab.len() as u32, 5, 16);
        // 5: .strtab (SHT_STRTAB=3)
        push_shdr(&mut elf, n_str, 3, 0, 0, str_off, strtab.len() as u32, 0, 0);
        // 6: .shstrtab (SHT_STRTAB=3)
        push_shdr(&mut elf, n_shstr, 3, 0, 0, shstr_off, shstrtab.len() as u32, 0, 0);

        let tmp_path = std::env::temp_dir().join(format!(
            "edt_symtab_only_{}.elf",
            std::process::id()
        ));
        std::fs::write(&tmp_path, &elf).expect("write temp elf");
        let index = crate::ElfIndex::load(&tmp_path).expect("load symtab-only elf");
        let _ = std::fs::remove_file(&tmp_path);

        assert_eq!(index.functions.len(), 1);
        assert_eq!(index.functions[0].name, "main");
        assert_eq!(
            index.variables.len(),
            2,
            "got variables: {:?}",
            index.variables.iter().map(|v| &v.name).collect::<Vec<_>>()
        );
        let cnt = index
            .resolve_member_chain("g_counter")
            .expect("g_counter resolved from .symtab");
        assert_eq!(cnt.address, 0x2000_0000);
        assert_eq!(cnt.size, 4);
        let foo = index
            .resolve_member_chain("ns::g_foo")
            .expect("ns::g_foo demangled and resolved from .symtab");
        assert_eq!(foo.address, 0x2000_0004);
        assert_eq!(foo.size, 12);
        assert_eq!(foo.encoding, crate::types::ValueEncoding::Composite);
    }
}
