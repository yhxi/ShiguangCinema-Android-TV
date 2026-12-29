# GitHub Actions 云端构建

公开仓库标准 Ubuntu 托管运行器，无需 Work 开机。Android 手机与 TV 共用一个 APK，不拆分版本、包名或签名。

在 Actions → Android build and release → Run workflow，选择 main。默认 publish=false，只跑 JVM 单测、离线 TV 回归、正式 Release 模式（无私人服务器预设）编译并生成 **UNSIGNED-CI-ONLY** 测试产物，保存 7 天；不能覆盖安装或当作正式版发布。真机验收独立进行。

正式发布（明确收到 pub 或 publish 的指令）：先递增 app/build.gradle.kts 的 versionName/versionCode，再提交源码；选择 publish=true。原签名必须通过校验，否则停止且不发布。工作流使用原 vX.Y.Z 标签与 ShiguangCinema-Android-TV-vX.Y.Z.apk 附件名；禁止重复或降级。签名及测试成功后创建草稿、校验附件 SHA256，再转正式发布。

## 正式签名配置（仅经用户明确授权）
旧版使用本地私有 keystore。不得更换密钥或上传源码/日志/普通变量。若用户明确允许在 GitHub Actions 私密 Secrets 中保存原密钥，则在仓库设置 Actions Secrets 配置 ANDROID_KEYSTORE_B64（原密钥库文件的 Base64）、ANDROID_STORE_PASSWORD、ANDROID_KEY_ALIAS、ANDROID_KEY_PASSWORD。只在明确发布时读取；不公开显示。原正式 v1.5.18 APK 的签名证书 SHA-256 为 `4855508fbe1725b12b821b2dfdd84e1ef42e2f294d19e747e70353aa069f3ab5`。缺少 Secrets 或不匹配均失败，不创建 Release。本地签名仍可作为备用。


Signing rehearsal: leave publish disabled and select sign_verify to verify the original APK certificate and upload only a CI-labeled signed artifact. No tag/release/version change occurs.
