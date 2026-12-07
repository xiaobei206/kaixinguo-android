## [0.4.67] - 2026-12-07

### openhongguo v1.0.8：HEVC VPS/DPB 兼容性修复
- 官方 APK 构建切换到自有 openhongguo v1.0.8，构建时校验实际 tag 对应的源码 SHA，并将 SDK 基线写入 Release 说明。
- 同步 HEVC level 归一化修复：根据 VPS 声明的 decoded-picture-buffer（DPB）容量选择合适 level，避免 1080p 等需要较多参考帧的流被错误降级到不满足 DPB 要求的 level。
- 修正发布构建使用的开心果诊断补丁脚本调用分隔符，确保最新 SDK 的诊断扩展能被完整应用；继续保留脱敏请求诊断、播放身份恢复与既有播放路线。
- 不改变 applicationId、固定签名、收藏、观看历史、播放进度或本地数据。

### 验证边界
- 发布 CI 必须通过 openhongguo Go 测试、mobile-core 测试、Android 单元测试、四种 ABI APK 构建和固定签名证书一致性校验。
- 自动化通过不等于所有 HEVC 编码、原先失败分集均已在真实手机完成播放验收；发布后仍应在目标设备复测对应内容。

## [0.4.66] - 2026-12-04

### openhongguo v1.0.7：独立播放身份与 Dynamic 路线
- 正式 APK 构建基线升级到自有 openhongguo v1.0.7（源码提交 `d4080728a1ee077ac776314e3a33b9d9b39b1146`），构建时继续校验实际 tag 对应的源码 SHA。
- 播放流程加入独立 MiniReel 播放身份：与片库匿名档案隔离，默认缓存 2 小时，并对并发身份刷新去重。
- 播放接口返回空响应或业务码 110001 时，先刷新播放身份，并在当前路线重试一次；之后仍按 VideoTab、Single、Dynamic、Multi、Legacy 的既定顺序有限回退。
- 诊断同时记录脱敏后的片库身份与实际播放身份指纹，身份刷新时追加新指纹，不输出原始设备 ID、Install ID、Token 或 Cookie。
- 保留开心果专用结构化诊断、匿名档案手动更换、播放 / CENC / Range 和本地用户数据；不改变 applicationId、固定签名、收藏、历史与播放进度。

### 验证边界
- 发布 CI 执行 SDK Go 测试、mobile-core 测试、Android 单元测试、四种 ABI APK 构建及签名证书一致性校验。
- 自动化通过不等于原先失败的剧集已在真实手机播放验收；本版用于用户实机试用，需重点观察原先失败分集、Dynamic 路线和播放身份恢复。

