# 短信中继测试（SmsRelay）

实时监听短信：命中关键词或验证码后，弹出通知并 POST 到飞书自定义机器人 Webhook。支持双卡标注 SIM 槽位。

## 功能

- 监听 `SMS_RECEIVED`
- 多关键词（每行一个，包含即命中）
- 验证码识别（含「验证码/校验码…」且抽出 4–8 位数字）
- 飞书 `msg_type=text` Webhook
- 双卡：尽量显示 `SIM1/SIM2 · 卡名`
- 事件日志 +「测试 Webhook」

## 用 Android Studio 打开

1. 打开本目录 `E:\HandleApp`
2. 等待 Gradle Sync
3. 连接手机，运行 `app`

或命令行（需已生成 wrapper）：

```bat
gradlew.bat assembleDebug
```

APK：`app\build\outputs\apk\debug\app-debug.apk`

## 真机测试步骤

1. 安装并打开「短信中继测试」
2. 点 **申请权限**（短信、电话状态、通知）
3. 点 **打开电池优化白名单**，允许忽略电池优化
4. 粘贴飞书群「自定义机器人」Webhook，点 **保存设置**
5. 先点 **测试 Webhook**，确认飞书能收到
6. 另用手机给测试机发短信，正文含 `验证码 123456` 或你配置的关键词
7. 看通知、App 内日志、飞书消息；双卡机注意日志里的 `SIM1/SIM2`

## 飞书机器人

群设置 → 机器人 → 添加自定义机器人 → 复制 Webhook。  
本 App 发送格式为飞书 text 消息，无需额外加签（若机器人开了签名校验需自行扩展）。

## 注意

- 国产 ROM 可能杀后台，请加自启动/后台运行白名单
- 本项目仅供联调测试，勿用于未授权监控他人短信
