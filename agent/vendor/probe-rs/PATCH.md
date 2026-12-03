# probe-rs 0.31.0 本地补丁说明

基准：crates.io `probe-rs@0.31.0`（与 `.crate` 归档逐文件比对，454 个文件一致，
未携带全局 Cargo registry 的任何历史改动）。本目录通过仓库根 `Cargo.toml` 的
`[patch.crates-io]` 生效，随仓库提交、可复现。

## 改动内容（唯一改动：`src/probe/cmsisdap/`）

1. 新增 `src/probe/cmsisdap/v2_registry.rs`
   - CMSIS-DAP v2 接口句柄共享注册表：按探针序列号登记
     `(nusb::Interface, in_ep, out_ep)`，采用单调递增代际令牌与防毒锁
     （poison-tolerant lock），提供 `register` / `get` / `unregister` / `unregister_token`。

2. `src/probe/cmsisdap/mod.rs`
   - `mod` 声明区追加 `pub mod v2_registry;`；
   - `CmsisDap` 结构体增加 `v2_reg_key: Option<(String, u64)>` 字段，`impl Drop for CmsisDap`
     在销毁时调用 `v2_registry::unregister_token` 精确注销，避免长期钉住
     `nusb::Interface` 与 WinUSB 独占句柄；
   - `impl CmsisDap` 新增私有方法 `v2_endpoints()`（读 V2 枚举成员，无副作用）；
   - `ProbeFactory::open` 在探针打开成功后调用 `v2_registry::register`
     登记句柄并保存令牌（失败不拦截打开流程——登记路径不产生错误返回）。

## 为什么需要

示波采样流水线（`debug-core/src/cmsisdap_pipeline.rs`）需要预提交 IN 缓冲 +
独立节拍提交 OUT，以解除"USB 完成回调迟到阻塞下一笔真实读取"的串行依赖。
该机制必须在 probe-rs 持有的同一 WinUSB 句柄上实现：Flash Pro 等探针的
WinUSB 驱动为独占打开，第二句柄 CreateFileW 返回 ERROR_ACCESS_DENIED
（同进程 dual_open 实验实证，2026-10-02）。

nusb 端点 busy 位按 DeviceState 记账、句柄释放即清除；probe-rs 自身的
bulk IO（`probe/usb_util.rs` InterfaceExt）每次调用瞬态开/关端点。因此
流水线在示波突发期间持有端点句柄、突发间隙释放，与 probe-rs 的瞬态访问
天然互斥（engine 单线程串行化保证无并发）。

## 兼容范围

- 仅影响 CMSIS-DAP V2 打开路径的登记动作，不改变任何 DAP 协议行为；
- 非 V2 探针（V1 HID、ST-Link、J-Link 等）路径零改动；
- 升级 probe-rs 版本时需按本说明重放（改动面 ~40 行）。

## 移除方式

`Cargo.toml` 删除 `[patch.crates-io]` 段并删除本目录即可完整还原上游行为。
