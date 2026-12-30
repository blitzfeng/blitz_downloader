# 个人账号与设备接口 v1

VPS 端点位于已确认的 HTTPS 站点及其代理前缀下的 `/nas-api/v1`。家庭端点位于私网 HTTPS 站点（同站反代为 5245，独立 LAN 网关为 5246）的 `/nas-access/v1`。除旧部署管理页面、媒体与 WebDAV 外均为 POST JSON。禁止重定向、缓存和请求体日志。每个部署绑定一个家庭和一个个人库所有者。示例使用字段占位符，不含可用秘密。

| 路径 | 输入 | 成功结果 |
|---|---|---|
| /login | username、password、可选 otp_code、app（watch 或 downloader）、name、pub、box、支持所有者的客户端传 appOwner=true 和安装签名 | accountId、owner、vpsToken、homeId、site、120 秒登记 grant |
| /devices/register | VPS 令牌、安装签名、grant、operation | device、address。重试原 operation 时使用新随机数并重新签名 |
| /devices/current/config | VPS 令牌、安装签名、device、homeId、revision（首次为 0）、可选 pinnedWss 布尔值 | pending 或 ready。后者含站点、身份、版本、地址、backup、ticket、可选 network、封装的 box 与 until |
| /devices/manage | 所有者家庭会话、安装签名、actor（本机安装 ID）、homeId、action（list、grant、withdraw、revoke），变更附目标 device、revision、operation | fresh、devices。只允许指定读写账号，变更须在登录后 300 秒内，超时返回 401 reauth_required。禁止撤销本机或给东看看授予写权 |
| 仅旧部署 /manage 和 /owner | 前者为 GET 管理页，后者每次验证独立管理密钥与新鲜登录，action 为 list、grant、withdraw 或 revoke。变更附 device、revision、operation | 本库设备列表、指纹、限定根、权限和 pending、active、revoking 或 revoked 状态 |
| /agent | 家庭端独立认证、homeId、acks 数组，每项含 device、revision、business、network 和可选 wrapped、until | 先撤销后新增的完整设备清单，leaseUntil 为服务端时间加 300 秒。幂等键为设备和代次，过期回执忽略 |
| 家庭 /session | ticket、安装签名 | 受限 session 和 expires。票据 90 秒、单次兑换，会话受授权清单租期约束 |
| 家庭 /logout | 家庭 session、空 JSON 对象、含正文的安装签名 | 立即停止该会话，离线时客户端仍清除登录 |
| 家庭 /api/me、/api/fs/list、/api/fs/get、/d/、/dav/ | 家庭 session、逐次安装签名，保留原始逻辑路径及请求方式 | 只读公开媒体接口或限定目录的 WebDAV 响应 |

已配置 `managerId` 时关闭网页和独立管理密钥接口。所有者的 `vpsToken` 是服务端用 Fernet 封装的家庭专用会话，绑定安装公钥与家庭，上游读写令牌不以明文交给客户端。每次管理请求重新向固定上游核验身份。旧只读账号仍可使用原视频库登录。切换账号不继承写权，安装 ID 不变。来源安装和目标安装分别核实，重复操作仅查询既有结果。

签名请求声明 `pinnedWss=true` 后，WSS 协调配置才返回 `network={name,peer,peerKey,subnet}`、`box` 和 `until`。地址仅允许已登录 VPS 主机的 `wss://<host>/nas-coord/v1`。peerKey 为标准 Base64 编码的 32 字节 EasyTier 节点公钥。旧客户端在此部署只获取局域网授权。Agent 快照中的 `network` 是全局开关，`networkTrial` 是允许试用的服务端安装 ID 数组，停发时两者均关闭，撤销优先。

安装公钥使用标准 Base64 DER SPKI。pub 为 P-256，box 为独立 RSA-2048 公钥。配置密文为 RSA OAEP SHA-256、MGF1 SHA-1。VPS 的家庭票据用 EdDSA 签名。原始 Authorization 只携带该站点认可的值。安装证明 X-Proof 是 SHA256withECDSA 签名的标准 Base64 DER。签名输入按行拼接方法、含前缀的实际请求路径及查询、X-Time（UTC 秒）、X-Nonce（随机 24 字节的无填充 URL Base64）、认证值和正文各自的 SHA-256 小写十六进制。无认证值按空串。家庭流式访问用空正文摘要，由 TLS 保护正文。时间偏差上限 60 秒，随机数不可重用。时长均为技术凭据有效期，与闲置过期策略独立。

示例登记请求 `{"grant":"<登记凭证>","operation":"<随机请求标识>"}`，示例响应 `{"device":"<服务端标识>","address":11}`。重试必须保留 operation，重新生成签名和随机数。

拒绝返回 HTTP 状态和 JSON，例如 `{"code":"revoked"}`。400 格式异常，401 身份失效或证明无效，403 未绑定、非只读或已撤销，404 设备或服务不存在，409 重放、版本冲突、额度不足或无地址，429 限流，502/503 上游异常或暂不可用。未确认写入先回读，不能自动重复 PUT。
