package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"sync"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/stats"
	"github.com/xtls/xray-core/infra/conf/serial"
	_ "github.com/xtls/xray-core/main/distro/all"
	_ "github.com/xtls/xray-core/proxy/tun"
)

// YUY-Box Xray JNI wrapper（Go 侧）。
//
// Kotlin 约定（com.yuybox.app.engine.xray.XrayNative）：
//
//	object XrayNative {
//	    init { System.loadLibrary("xray") }
//	    external fun nativeStart(configJson: String, tunFd: Int, homeDir: String, generation: Long): String?
//	    external fun nativeStop(): String?
//	    external fun version(): String
//	    external fun queryStats(): String
//	}
//
// start()/stop() 返回 null 表示成功，非 null 为错误消息；version() 返回 "26.9.30"
// 这类版本号；queryStats() 返回 {"<outboundTag>":{"uplink":N,"downlink":N}}（失败或
// 未启动返回 "{}"）。JNI 函数在 jni.c（符号 Java_com_yuybox_app_engine_xray_XrayNative_*）。
//
// 线程安全：全局 stateMu 保护 Start/Stop/QueryStats；任意时刻最多一个 Xray 实例。
// 重复 Start 会先关闭旧实例；Stop 在未启动时返回 nil；Close 后 instance 置 nil。
//
// 环境变量（Xray 在配置/启动时读取）：
//   - tunFd > 0: xray.tun.fd = tunFd；否则清除，避免沿用上一次的 fd。
//   - homeDir 非空: xray.location.asset / xray.location.cert 指向 homeDir（geoip.dat、
//     geosite.dat 与证书等资源从这里读取）。不调用 os.Chdir（避免改变 JVM 进程全局
//     工作目录）；homeDir 为空时清除这两个变量。Xray 没有 core.SetAssetLocation API，
//     资源路径只由 platform.GetAssetLocation 读取上述环境变量决定。
//
// 日志级别/输出由配置里的 log 字段决定，wrapper 不覆盖。Android 上进程 stdout 一般
// 不可见，需要错误日志时请由配置把 error 指向 homeDir 下的文件（access 可设 none）。
// TUN 由 Xray v26.9.30 原生 proxy/tun inbound 提供（读取 xray.tun.fd），不引入 tun2socks。
var (
	stateMu  sync.Mutex
	instance *core.Instance
)

// Start 按 JSON 配置启动一个新的 Xray 实例。
//
// configJSON 是 D 线配置生成器产出的完整 Xray JSON（通常含 stats:{} 与 policy.system
// 统计开关，以及 protocol="tun" 的 inbound）；wrapper 不修改它，只设置 xray.tun.fd。
// tunFd <= 0 时不设置 fd（非 TUN 配置用）；tunFd < 0 视为调用错误。
//
// 失败时不会留下半启动实例；返回 error 供 JNI 转成非 null 字符串。
func Start(configJSON string, tunFd int, homeDir string, generation int64) error {
	stateMu.Lock()
	defer stateMu.Unlock()

	if instance != nil {
		previous := instance
		instance = nil
		// 重复 Start 前自动 Stop；旧实例 Close 失败不阻塞新配置接管。
		_ = previous.Close()
	}

	if strings.TrimSpace(configJSON) == "" {
		return errors.New("xray: empty config")
	}
	if tunFd < 0 {
		return fmt.Errorf("xray: invalid tun fd %d", tunFd)
	}

	if homeDir != "" {
		if err := os.MkdirAll(homeDir, 0o700); err != nil {
			return fmt.Errorf("xray: create home dir: %w", err)
		}
		if err := os.Setenv("xray.location.asset", homeDir); err != nil {
			return fmt.Errorf("xray: set asset location: %w", err)
		}
		if err := os.Setenv("xray.location.cert", homeDir); err != nil {
			return fmt.Errorf("xray: set cert location: %w", err)
		}
	} else {
		_ = os.Unsetenv("xray.location.asset")
		_ = os.Unsetenv("xray.location.cert")
	}

	if tunFd > 0 {
		if err := os.Setenv("xray.tun.fd", strconv.Itoa(tunFd)); err != nil {
			return fmt.Errorf("xray: set tun fd: %w", err)
		}
	} else {
		_ = os.Unsetenv("xray.tun.fd")
	}

	config, err := serial.LoadJSONConfig(strings.NewReader(configJSON))
	if err != nil {
		return fmt.Errorf("xray: load config: %w", err)
	}
	ctx, err := ownerContext(config, tunFd, jniOwnerGuard(generation))
	if err != nil {
		return err
	}
	inst, err := core.NewWithContext(ctx, config)
	if err != nil {
		return fmt.Errorf("xray: create instance: %w", err)
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return fmt.Errorf("xray: start instance: %w", err)
	}
	instance = inst
	return nil
}

// Stop 关闭当前实例；未启动时返回 nil。
func Stop() error {
	stateMu.Lock()
	defer stateMu.Unlock()

	if instance == nil {
		return nil
	}
	inst := instance
	instance = nil
	if err := inst.Close(); err != nil {
		return fmt.Errorf("xray: close instance: %w", err)
	}
	return nil
}

// Version 返回 Xray 版本号（例如 "26.9.30"）。
func Version() string {
	return core.Version()
}

// outboundTraffic 是 QueryStats 中单个 outbound tag 的累计字节数。
type outboundTraffic struct {
	Uplink   int64 `json:"uplink"`
	Downlink int64 `json:"downlink"`
}

// QueryStats 返回 JSON 对象：{"<outboundTag>":{"uplink":<bytes>,"downlink":<bytes>}}。
//
// 计数来自 app/stats manager 的 outbound>>>TAG>>>traffic>>>uplink/downlink 计数器。
// 只有配置包含 "stats": {} 且在 "policy": {"system": {"statsOutboundUplink": true,
// "statsOutboundDownlink": true}} 打开了系统统计时这些计数器才会被注册；否则返回 {}。
// 未启动或没有统计 feature 时返回 {}。返回值总是合法 JSON，供 Kotlin 用 org.json 解析。
func QueryStats() string {
	stateMu.Lock()
	defer stateMu.Unlock()

	result := make(map[string]*outboundTraffic)
	if instance != nil {
		if manager, ok := instance.GetFeature(stats.ManagerType()).(stats.Manager); ok && manager != nil {
			const (
				prefix = "outbound>>>"
				marker = ">>>traffic>>>"
			)
			manager.VisitCounters(func(name string, counter stats.Counter) bool {
				if counter == nil || !strings.HasPrefix(name, prefix) {
					return true
				}
				rest := strings.TrimPrefix(name, prefix)
				index := strings.LastIndex(rest, marker)
				if index <= 0 {
					return true
				}
				tag := rest[:index]
				direction := rest[index+len(marker):]
				if direction != "uplink" && direction != "downlink" {
					return true
				}
				entry := result[tag]
				if entry == nil {
					entry = &outboundTraffic{}
					result[tag] = entry
				}
				if direction == "uplink" {
					entry.Uplink = counter.Value()
				} else {
					entry.Downlink = counter.Value()
				}
				return true
			})
		}
	}

	encoded, err := json.Marshal(result)
	if err != nil {
		return "{}"
	}
	return jniSafeText(string(encoded))
}

// jniSafeText 保证字符串能被 JNI NewStringUTF 安全接收：合法 UTF-8、不含 NUL、仅含
// BMP 字符（BMP 的标准 UTF-8 与 JNI modified UTF-8 编码一致）。非 BMP 字符（emoji）
// 替换为 '?'，NUL 丢弃。
func jniSafeText(value string) string {
	value = strings.ToValidUTF8(value, "\uFFFD")
	needsRewrite := false
	for _, r := range value {
		if r == 0 || r > 0xFFFF {
			needsRewrite = true
			break
		}
	}
	if !needsRewrite {
		return value
	}
	var builder strings.Builder
	builder.Grow(len(value))
	for _, r := range value {
		if r == 0 {
			continue
		}
		if r > 0xFFFF {
			builder.WriteByte('?')
			continue
		}
		builder.WriteRune(r)
	}
	return builder.String()
}

// 以下 goXray* 由 jni.c 调用：返回的 *C.char 由 C.CString 分配（malloc），
// jni.c 用 free() 释放；NULL 表示成功（仅 start/stop）或失败。
// 导出函数用 defer recover 兜住 Go panic，避免跨 cgo 边界崩溃（转为错误消息/空结果）。

func cString(value *C.char) string {
	if value == nil {
		return ""
	}
	return C.GoString(value)
}

func cErrorMessage(err error) *C.char {
	if err == nil {
		return nil
	}
	return C.CString(jniSafeText(err.Error()))
}

//export goXrayStart
func goXrayStart(configJSON *C.char, tunFd C.int, homeDir *C.char, generation C.longlong) (result *C.char) {
	defer func() {
		if recovered := recover(); recovered != nil {
			result = C.CString(jniSafeText(fmt.Sprintf("xray: panic: %v", recovered)))
		}
	}()
	return cErrorMessage(Start(cString(configJSON), int(tunFd), cString(homeDir), int64(generation)))
}

//export goXrayStop
func goXrayStop() (result *C.char) {
	defer func() {
		if recovered := recover(); recovered != nil {
			result = C.CString(jniSafeText(fmt.Sprintf("xray: panic: %v", recovered)))
		}
	}()
	return cErrorMessage(Stop())
}

//export goXrayVersion
func goXrayVersion() (result *C.char) {
	defer func() {
		if recovered := recover(); recovered != nil {
			result = C.CString("unknown")
		}
	}()
	return C.CString(Version())
}

//export goXrayQueryStats
func goXrayQueryStats() (result *C.char) {
	defer func() {
		if recovered := recover(); recovered != nil {
			result = C.CString("{}")
		}
	}()
	return C.CString(QueryStats())
}

// main 仅用于满足 -buildmode=c-shared 的 main 包要求；JNI 入口在 jni.c。
func main() {}
