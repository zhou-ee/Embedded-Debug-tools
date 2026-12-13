//! Exercise the actual GCC .symtab and DWARF pair when the Arm toolchain is installed.
use elf_info::{ElfIndex, ValueEncoding};
use std::process::Command;

#[test]
fn qualified_static_multiple_inheritance_and_constexpr() {
    let compiler = "arm-none-eabi-g++";
    if Command::new(compiler).arg("--version").output().is_err() {
        eprintln!("Skipping Arm ELF fixture: {compiler} unavailable");
        return;
    }
    let dir = std::env::temp_dir().join(format!("edt_cpp_layout_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let source = dir.join("layout.cpp");
    let elf = dir.join("layout.elf");
    std::fs::write(
        &source,
        r#"
        namespace app {
            struct Left { int common; };
            struct Right { int common; float value; };
            struct Device : Left, Right { int own; static int shared; };
            int Device::shared;
            int global;
            Device& instance() { static Device object; return object; }
            constexpr float table[2] = { 0.25f, 0.5f };
            const float *keep = table;
        }
        extern "C" int entry() { return app::instance().own; }
        "#,
    )
    .unwrap();
    let status = Command::new(compiler)
        .args(["-std=c++17", "-g", "-O0", "-nostdlib", "-Wl,-e,entry"])
        .arg(&source)
        .arg("-o")
        .arg(&elf)
        .status()
        .unwrap();
    assert!(status.success());
    let index = ElfIndex::load(&elf).unwrap();
    std::fs::remove_file(&source).unwrap();
    std::fs::remove_file(&elf).unwrap();
    std::fs::remove_dir(&dir).unwrap();

    let root = "app::instance()::object";
    assert_eq!(index.static_members, ["app::Device::shared"]);
    let obj = index.resolve_member_chain(root).unwrap();
    assert_eq!(obj.type_name, "app::Device");
    assert_eq!(
        obj.members,
        index.resolve_member_chain("object").unwrap().members
    );
    let right = index
        .resolve_member_chain(&format!("{root}.<base:app::Right>"))
        .unwrap();
    assert_eq!(right.address, obj.address + 4);
    assert_eq!(right.members.len(), 2);
    assert!(index
        .resolve_member_chain(&format!("{root}.common"))
        .is_none());
    let field = index
        .resolve_member_chain(&format!("{root}.value"))
        .unwrap();
    assert_eq!(field.address, obj.address + 8);
    assert_eq!(field.encoding, ValueEncoding::Float);
    let table = index.resolve_member_chain("app::table").unwrap();
    assert_eq!(table.members.len(), 2);
    assert_eq!(table.members[1].address, table.address + 4);
    assert_eq!(table.members[1].encoding, ValueEncoding::Float);
}
