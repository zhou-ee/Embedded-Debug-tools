#!/usr/bin/env python3
"""用真实 ARM 交叉工具链对 EDT 固件源码做语法检查。

背景：examples/edt-rtt/ 同时被宿主离线测试（本机 gcc）与目标固件
（arm-none-eabi-gcc）编译——宿主通过不代表目标通过（如 __builtin_arm_ldrex
这类仅部分工具链提供的内置函数）。本脚本复现目标工具链视角的编译。

用法：
  python scripts/edt_arm_syntax_check.py            # 从 PATH 找 arm-none-eabi-g++
  EDT_ARM_GXX=<路径> python scripts/edt_arm_syntax_check.py
  python scripts/edt_arm_syntax_check.py <g++ 路径>

edt_scope.cpp 可选与 edt_uart.h 联用；额外 include 目录（os.pathsep
分隔）通过 EDT_ARM_SYNTAX_INC 提供，例如：
  EDT_ARM_SYNTAX_INC="<工程>/Drivers/STM32G4xx_HAL_Driver/Inc;<工程>/Drivers/CMSIS/Device/ST/STM32G4xx/Include;<工程>/Drivers/CMSIS/Include"

退出码 0 = 目标工具链语法检查通过。
"""
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "examples", "edt-rtt", "edt_scope.cpp")
INC = os.path.join(ROOT, "examples", "edt-rtt")


def find_gxx(explicit: str | None) -> str:
    if explicit:
        return explicit
    for env_key in ("EDT_ARM_GXX", "EDT_ARM_GCC"):
        env = os.environ.get(env_key)
        if env and os.path.isfile(env):
            return env
    on_path = shutil.which("arm-none-eabi-g++")
    if on_path:
        return on_path
    print(
        "未找到 arm-none-eabi-g++：请安装后加入 PATH，"
        "或用 EDT_ARM_GXX 环境变量/第一个参数指定完整路径"
    )
    sys.exit(2)


def main() -> int:
    gxx = find_gxx(sys.argv[1] if len(sys.argv) > 1 else None)
    cmd = [
        gxx,
        "-mcpu=cortex-m4",
        "-mthumb",
        "-std=gnu++17",
        "-fsyntax-only",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-I",
        INC,
    ]
    extra = os.environ.get("EDT_ARM_SYNTAX_INC")
    if extra:
        for d in extra.split(os.pathsep):
            if d:
                cmd += ["-I", d]
    defs = os.environ.get("EDT_ARM_SYNTAX_DEFS", "STM32G431xx,USE_HAL_DRIVER")
    for d in defs.split(","):
        if d:
            cmd += ["-D", d.strip()]
    cmd.append(SRC)
    print(">", " ".join(cmd))
    done = subprocess.run(cmd, capture_output=True, text=True)
    sys.stdout.write(done.stderr or "")
    if done.returncode == 0:
        print("ARM 目标语法检查通过")
        return 0
    print(f"ARM 目标语法检查失败（退出码 {done.returncode}）")
    return done.returncode


if __name__ == "__main__":
    sys.exit(main())
