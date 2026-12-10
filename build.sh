#!/bin/bash
# 一键打包 tunlink：自动定位 JDK21 + 执行 mvn package
# 用法: ./build.sh              # 完整构建（含前端）
#       ./build.sh -Dskip.frontend=true   # 跳过前端构建
cd "$(dirname "$0")" || exit 1

# 自动定位 JAVA_HOME（macOS），无需手动配置
if [ -x /usr/libexec/java_home ]; then
    export JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home)"
    export PATH="$JAVA_HOME/bin:$PATH"
fi
# 兜底常见工具安装路径（homebrew）
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"

java -version >/dev/null 2>&1 || { echo "ERROR: 未找到 Java，请安装 JDK 21：brew install --cask temurin@21"; exit 1; }
command -v mvn >/dev/null 2>&1 || { echo "ERROR: 未安装 Maven，执行：brew install maven"; exit 1; }

mvn package -DskipTests "$@"
if [ $? -eq 0 ]; then
    echo ""
    echo "=========================================="
    echo " 打包成功，发布包位置："
    ls -lh distribution/*.tar.gz distribution/*.zip 2>/dev/null | awk '{print "   " $9 "  (" $5 ")"}'
    echo " 部署方法见 docs/部署操作文档.md"
    echo "=========================================="
fi
