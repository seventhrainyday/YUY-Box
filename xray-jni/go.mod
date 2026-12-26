module yuybox/xray-jni

go 1.27

require github.com/xtls/xray-core v0.0.0-20261227000000-000000000000

// 注意：仓库内的 go.mod 仅声明模块；scripts/build-xray.sh 会把 xray-jni/ 复制到
// 临时 module 目录并生成带 replace（指向钉版 Xray 源码 clone）的 go.mod 与 go.sum
// 后再交叉编译。不要在此处写死本机 replace 路径。
