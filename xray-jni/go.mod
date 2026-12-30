module yuybox/xray-jni

go 1.27

require github.com/xtls/xray-core v0.0.0-20261222153708-cb0b20ee851d

// 注意：仓库内的 go.mod 仅声明模块；scripts/build-xray.sh 会把 xray-jni/ 复制到
// 临时 module 目录并补上 replace（指向钉版 Xray 源码副本）与 go.sum
// 后再交叉编译。不要在此处写死本机 replace 路径。
