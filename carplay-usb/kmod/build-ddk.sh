#!/usr/bin/env bash
# 为指定的谷歌 GKI 内核编译 carplay_gadget.ko。先解开 ghcr.io/ylarod/ddk 对应版本的镜像，并把其中的 opt/ddk 放到 /opt/ddk。
#   build-ddk.sh android15-6.6 6.6.118-android15-8-gc4127a25dcf3-ab15863337-4k 15863337
# 参数依次为：内核分支、手机的 uname -r、内核版本里 ab 后面的构建号。
# DDK 自带的 modpost 去掉了接口校验表，这里换回内核原版，让手机在接口不一致时拒绝加载。
set -euo pipefail
branch=$1 release=$2 build=$3; here=$(cd "$(dirname "$0")" && pwd)
k=/opt/ddk/kdir/$branch src=/opt/ddk/src/$branch
export PATH=$(ls -d /opt/ddk/clang/*/bin | head -1):$PATH
commit=$(sed -E 's/.*-g([0-9a-f]+)-ab.*/\1/' <<< "$release")
curl -fsSL "https://ci.android.com/builds/submitted/$build/kernel_aarch64/latest/raw/vmlinux.symvers" -o "$k/Module.symvers"
curl -fsSL "https://android.googlesource.com/kernel/common/+/$commit/scripts/mod/modpost.c?format=TEXT" | base64 -d > "$src/scripts/mod/modpost.c"
(cd "$k/scripts/mod" && files=("$src"/scripts/mod/{modpost,file2alias,sumversion}.c)
 [ -f "$src/scripts/mod/symsearch.c" ] && files+=("$src/scripts/mod/symsearch.c")
 gcc -O2 -w -I. -I"$src/scripts/mod" -I"$src/scripts/include" -o modpost.new "${files[@]}" && mv modpost.new modpost)
echo "#define UTS_RELEASE \"$release\"" > "$k/include/generated/utsrelease.h"
make -C "$k" M="$here" ARCH=arm64 LLVM=1 LLVM_IAS=1 CONFIG_DEBUG_INFO_BTF_MODULES= modules
llvm-strip --strip-debug "$here/carplay_gadget.ko"
llvm-readelf -S "$here/carplay_gadget.ko" | grep -q '__versions .* 000000 00 ' && { echo "没有接口校验表，不要使用"; exit 1; }
strings "$here/carplay_gadget.ko" | grep '^vermagic='
