# `:core-backup`

纯 Kotlin/JVM（JVM 17）模块：备份包模型、口令加密、文件编解码、恢复差异预览、轻量 WebDAV 客户端。
仅依赖 `kotlinx-serialization-json`、OkHttp 5 与 `core-model`。

## 文件

| 文件 | 内容 |
|---|---|
| `BackupModels.kt` | `BackupPayload`（schema/formatVersion/profiles/groups/rules/subscriptions/settings） |
| `BackupCrypto.kt` | `BackupCrypto` 口令加密信封、`BackupException` |
| `BackupCodec.kt` | `BackupCodec` 编解码、`RestoreDiff` 与 `preview` |
| `WebDavClient.kt` | `WebDavConfig`/`WebDavClient`/`WebDavResult`/`WebDavDownload`/`WebDavEntry`/`WebDavException` |

## 备份文件格式

`BackupCodec.encode` 选择 **包装格式**（不直接输出裸加密信封）：

```json
// 明文备份（password == null）
{"format":"yuybox-backup","version":1,"encrypted":false,"payload":{ ...BackupPayload... }}

// 加密备份（password != null）
{"format":"yuybox-backup","version":1,"encrypted":true,"envelope":{ ...加密信封... }}
```

加密时文件里没有 `payload`；`envelope` 是 JSON 对象（不是转义字符串）。

`decode` 额外兼容直接把 `BackupCrypto.encrypt` 的输出作为文件内容（裸加密信封）。
明文/加密包装的 `version` 目前仅支持 `1`；未知 `format`、未知包装 `version`、非法 JSON、
非法载荷均抛 `BackupException(code="INVALID_BACKUP")`。文本超过 50 MB（按 UTF-16 char）
在入口抛 `BACKUP_TOO_LARGE`，空文本抛 `INVALID_BACKUP`。载荷的 `schema` 必须为
`yuybox-backup-payload`、`formatVersion` 必须为 `1`（缺省时使用默认值）。

### 加密信封（`BackupCrypto`）

```json
{
  "format": "yuybox-backup-envelope",
  "version": 1,
  "encrypted": true,
  "kdf": "PBKDF2WithHmacSHA256",
  "iterations": 600000,
  "salt": "<base64, 16 bytes>",
  "cipher": "AES-256-GCM",
  "iv": "<base64, 12 bytes>",
  "ciphertext": "<base64, AES/GCM/NoPadding，128-bit tag>"
}
```

- PBKDF2WithHmacSHA256 → 256-bit AES key；盐每次随机 16 字节，IV 每次随机 12 字节。
- AAD 固定为 `yuybox-backup-envelope:v1`。新备份使用 600 000 次迭代，旧版 120 000 次信封仍可读取。
- 解密先校验 `format`/`version`/`encrypted`/`kdf`/`cipher`、`iterations`（10 000..2 000 000）、
  盐/IV/密文长度与 Base64，再派生密钥；避免恶意文件用超大迭代次数拖死客户端。
- 口令错或盐/IV/密文被改 → `BAD_PASSWORD_OR_TAMPERED`；信封结构非法 → `INVALID_ENVELOPE`；
  口令为空 → `PASSWORD_REQUIRED`；设备缺少算法 → `CRYPTO_UNAVAILABLE`。
- `isEncrypted(text)` 对加密信封与加密包装都返回 true，不解密、不输出内容。

### `BackupCodec.preview` 语义

- profiles/groups/subscriptions 按 **id** 对比；全字段不等即 changed（仅名称相同不算相同）。
- 新增/变更名称取 incoming.name（空则 id）；删除取 current.name（空则 id）。
  `currentProfilesResolvedForName=false` 时删除的节点直接显示 id。
- 名称列表按 (展示名, id) 稳定升序；rules 按 id 仅计数 added/removed/changed。
- settings 通过序列化为 `JsonObject` 对比顶层字段名，变化字段名升序；每个变化字段
  计入 `totalChanged`，因此仅设置变化时 `isEmpty == false`。

## WebDAV 行为（`WebDavClient`）

- `baseUrl` 仅允许通过 `https://` 通信；匿名请求同样拒绝明文 HTTP，且不自动跟随重定向。保留路径前缀。`remotePath` 相对 baseUrl，
  每段使用 UTF-8 百分号编码（保留 `/`），拒绝空路径、目录路径（以 `/` 结尾）与 `.`/`..` 段。
  拼接时去除多余 `/`，清空 baseUrl 的 query/fragment。
- 仅当 `username` 非空时发送 Basic Authorization。密码、Authorization 头、备份内容不写入
  异常消息或日志。
- `testConnection()`：`PROPFIND Depth: 0` 到 baseUrl 目录，不创建目录、不抛异常。
  2xx/207 → `ok=true`；401/403 → `ok=false` 且 message 以 `AUTH_FAILED:` 开头；
  404 → `ok=false` 且 message 以 `NOT_FOUND:` 开头；其他 HTTP → `HTTP_ERROR:`；
  网络异常 → `ok=false`、`httpCode=0`、`NETWORK_ERROR:`。
- `upload(content, etag)`：先对 remotePath 的每一级父目录 `MKCOL`（2xx/405 继续），
  再 `PUT application/json; charset=utf-8`，`etag != null` 时加 `If-Match`。
  成功 2xx 返回 `ok=true` 与响应 ETag；失败抛 `WebDavException`：
  401/403→`AUTH_FAILED`，MKCOL 其他失败→`MKCOL_FAILED`，PUT 412→`PRECONDITION_FAILED`，
  PUT 其他失败→`UPLOAD_FAILED`，网络异常→`NETWORK_ERROR`。
- `download()`：`GET`；404 → null；401/403→`AUTH_FAILED`；其他非 2xx→`DOWNLOAD_FAILED`；
  成功返回内容、`ETag`、`Last-Modified`。
- `listBackups()`：对 remotePath 的父目录 `PROPFIND Depth: 1`，用正则解析
  `<response>/<href>/<displayname>/<resourcetype>/<getcontentlength>/<getlastmodified>`
  （不引入 XML 库），排除目录自身，按 (displayName, href) 排序；404 → 空列表；
  401/403→`AUTH_FAILED`；其他失败→`LIST_FAILED`。
- 备份文本的 encode/decode 由 App 层组合 `BackupCodec` 与本类完成。

## 测试

```bash
export JAVA_HOME="$JAVA_HOME"
export ANDROID_HOME="${ANDROID_HOME:?set Android SDK}" ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH=$JAVA_HOME/bin:$PATH
./gradlew --no-daemon :core-backup:test
```

测试全部使用假数据（`dav.example.com`、用户 `tester`、口令 `test-password`、
文档保留 IP `198.51.100.x` / `203.0.113.x`）。WebDAV 测试只访问本地 MockWebServer；
依赖 `com.squareup.okhttp3:mockwebserver:5.5.1` 的兼容包（`okhttp3.mockwebserver.*`）。
