#!/usr/bin/env bash
# 为 OPPO Find N3（android13-5.15，KMI 第 8 代）编译 carplay_gadget.ko。
# 先解开 ghcr.io/ylarod/ddk:android13-5.15，并把其中的 opt/ddk 放到 /opt/ddk。
#   build-ddk-5.15.sh 5.15.197-android13-8-o-01222-g2edadc49749d
# OPPO 没有公开这一版的构建产物，接口校验值用它公开的 Find N3 内核（同一代 KMI）里的 ABI 清单逐个核对。
set -euo pipefail
release=$1; here=$(cd "$(dirname "$0")" && pwd); branch=android13-5.15
oppo=https://raw.githubusercontent.com/oppo-source/android_kernel_common_oppo_sm8550/oppo/sm8550_b_16.0.0_find_n3
k=/opt/ddk/kdir/$branch src=/opt/ddk/src/$branch
root=$(mktemp -d); tmp=$root/scripts/mod; mkdir -p "$tmp"; ln -s "$src/include" "$root/include"
export PATH=/opt/ddk/clang/clang-r450784e/bin:$PATH
# DDK 自带的 modpost 去掉了接口校验表，换回内核原版。
for f in modpost.c modpost.h file2alias.c sumversion.c; do curl -fsSL -o "$tmp/$f" "$oppo/scripts/mod/$f"; done
cp "$k"/scripts/mod/{elfconfig.h,devicetable-offsets.h} "$tmp/"
gcc -O2 -w -I"$tmp" -I"$src/scripts/include" -o "$k/scripts/mod/modpost" "$tmp"/{modpost,file2alias,sumversion}.c
echo "#define UTS_RELEASE \"$release\"" > "$k/include/generated/utsrelease.h"
make -C "$k" M="$here" ARCH=arm64 LLVM=1 LLVM_IAS=1 CONFIG_DEBUG_INFO_BTF_MODULES= modules
llvm-strip --strip-debug "$here/carplay_gadget.ko"
curl -fsSL -o "$tmp/abi.xml" "$oppo/android/abi_gki_aarch64.xml"
python3 - "$here/carplay_gadget.ko" "$tmp/abi.xml" <<'P'
import re, struct, subprocess, sys
d = open(sys.argv[1], 'rb').read()
m = re.search(r'__versions\s+PROGBITS\s+\w+ (\w+) (\w+)', subprocess.check_output(['llvm-readelf', '-SW', sys.argv[1]], text=True))
off, size = int(m[1], 16), int(m[2], 16)
abi = {n: int(c, 16) for n, c in re.findall(r"<elf-symbol name='([^']+)'[^>]*crc='([^']*)'", open(sys.argv[2]).read())}
rows = [(d[i + 8:i + 64].split(b'\0')[0].decode(), struct.unpack('<Q', d[i:i + 8])[0]) for i in range(off, off + size, 64)]
bad = [n for n, c in rows if abi.get(n) != c]
if not rows or bad: sys.exit(f'接口校验值不一致，不要使用：{bad}')
print(f'{len(rows)} 个接口的校验值全部一致')
P
strings "$here/carplay_gadget.ko" | grep '^vermagic='
