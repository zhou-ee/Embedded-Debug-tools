//! ELF 索引缓存：路径 → ElfIndex，按 mtime 失效重建。
//! 解析一次需数百毫秒，全部查询走缓存。

use elf_info::ElfIndex;
use parking_lot::Mutex;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::SystemTime;

struct Entry {
    index: Arc<ElfIndex>,
    stamp: Option<(SystemTime, u64)>,
}

pub struct ElfCache {
    entries: Mutex<HashMap<PathBuf, Entry>>,
}

impl Default for ElfCache {
    fn default() -> Self {
        Self {
            entries: Mutex::new(HashMap::new()),
        }
    }
}

impl ElfCache {
    /// 取（必要时加载/重建）指定路径的索引；加载在调用方线程之外发生，由调用方决定是否放线程。
    pub fn get(&self, path: &Path) -> Result<Arc<ElfIndex>, String> {
        const MAX_ENTRIES: usize = 16;
        let canonical = path
            .canonicalize()
            .map_err(|e| format!("ELF 路径不存在: {} ({e})", path.display()))?;
        let stamp = std::fs::metadata(&canonical)
            .ok()
            .and_then(|m| m.modified().ok().map(|t| (t, m.len())));
        // 快路径：命中且元数据一致（mtime + size），直接返回；无法获取元数据时不命中缓存。
        if stamp.is_some() {
            let entries = self.entries.lock();
            if let Some(entry) = entries.get(&canonical) {
                if entry.stamp == stamp {
                    return Ok(entry.index.clone());
                }
            }
        }
        // 慢路径：ElfIndex::load 需数百毫秒，必须在锁外执行——elf_resolve /
        // elf_type_at_addr 在主读循环线程上同步调 get，锁内加载会让读循环停摆
        let index = ElfIndex::load(&canonical)
            .map_err(|e| format!("ELF 解析失败: {}: {e:?}", canonical.display()))?;
        let index = Arc::new(index);
        let mut entries = self.entries.lock();
        // 双检：加载期间其他线程可能已重建同一索引，复用避免重复持有两份
        if stamp.is_some() {
            if let Some(entry) = entries.get(&canonical) {
                if entry.stamp == stamp {
                    return Ok(entry.index.clone());
                }
            }
        }
        // 活动索引由会话持有，逐出缓存项不影响正在使用的快照。
        if entries.len() >= MAX_ENTRIES && !entries.contains_key(&canonical) {
            if let Some(victim) = entries.keys().next().cloned() {
                entries.remove(&victim);
            }
        }
        entries.insert(canonical.clone(), Entry { index: index.clone(), stamp });
        Ok(index)
    }

}
