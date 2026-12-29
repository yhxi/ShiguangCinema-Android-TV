# 时光影院 Android/TV 维护规则

- Android/TV 共用包名与同一签名证书。版本号在 app/build.gradle.kts 中维护；仅发布时递增 versionName 和 versionCode。
- 用户明确说 pub / publish 后才发布。优先 GitHub Actions；详见 .github/BUILD.md。没有授权原签名材料时只能构建验证包，不能使用新密钥冒充正式版，不能上传 keystore、密码或服务器预设到公开仓库。
- 自动测试不能替代真实手机/TV 验收；不得声称未实测的设备通过。
