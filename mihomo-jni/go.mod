module yuybox/mihomo-jni

go 1.20

require (
	github.com/metacubex/mihomo v1.19.36
	go.yaml.in/yaml/v3 v3.0.5
)

// 与 github.com/metacubex/mihomo v1.19.36 的 go.mod 保持一致（依赖模块的 replace 不生效，必须复制）。
replace google.golang.org/protobuf => github.com/metacubex/protobuf-go v0.0.0-20260306035419-7ceee0674686
