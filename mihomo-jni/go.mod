module yuybox/mihomo-jni

go 1.20

require (
	github.com/metacubex/mihomo v1.19.0
	github.com/metacubex/utls v1.8.8
	gopkg.in/yaml.v3 v3.0.1
)

// 与 github.com/metacubex/mihomo v1.19.0 的 go.mod 保持一致（依赖模块的 replace 不生效，必须复制）。
replace github.com/sagernet/sing => github.com/metacubex/sing v0.0.0-20241121030428-33b6ebc52000
