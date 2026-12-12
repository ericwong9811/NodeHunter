# 节点猎手 NodeHunter

自动抓取公开订阅源 → 解析去重 → TCP 初筛 → 内置 Xray 核心走真实链路测「延迟 + 下行」→ 输出合格节点（默认 50 个）。

## 编译（手机浏览器即可）
1. GitHub 新建一个仓库，把本目录全部文件上传（含 `.github` 文件夹）。
2. 仓库页面 → Actions → Build APK → Run workflow。
3. 约 5 分钟后在该次运行底部 Artifacts 下载 `NodeHunter-apk`，解压得到 `app-debug.apk`，安装（需 arm64 手机）。

## 使用
- 先关闭手机上所有 VPN/代理（App 检测到 VPN 会拒绝测速），用国内网络直连。
- 默认阈值：TCP≤200ms、真实延迟≤200ms、下行≥5Mbps、50 个；可在界面修改。
- 结果可「复制订阅」(Base64)、「复制链接」(明文)、「分享」，导入你自己的代理客户端使用。

## 测试流程
1. 抓取：9 个公开订阅源，raw.githubusercontent.com 不通时自动换 jsDelivr 等镜像。
2. TCP：解析域名 + 2 次 TCP 握手取最小值，≤阈值的按延迟排序。
3. 真实链路：每个候选启动一个 Xray（本地 SOCKS），经代理请求 generate_204 三次取最小值作「真实延迟」；达标再经代理下载 Cloudflare 测速文件最多 6 秒算 Mbps。6 个 Xray 并发，凑满数量即停。

## 支持协议
vmess / vless（含 Reality）/ trojan / shadowsocks；传输 tcp / ws / grpc / h2 / httpupgrade / xhttp。不支持 kcp、quic、带插件的 SS。
