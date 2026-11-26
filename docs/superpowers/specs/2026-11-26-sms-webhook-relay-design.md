# SMS → Webhook 中继测试 App 设计

日期：2026-11-26  
状态：待用户确认后实现

## 1. 目标

做一个可安装的 Android 测试 App：实时监听短信；当正文命中任一关键词，或识别为验证码短信时，立刻：

1. 弹出本地通知  
2. 在 App 内写入事件日志  
3. POST 到用户配置的 Webhook（如飞书自定义机器人）

用于验证「短信到达 → 条件匹配 → 秒级外发」是否可行，并支持双卡场景下标注来自哪张卡。

## 2. 非目标（本版不做）

- 打开飞书 / 其他 App 并用无障碍模拟点击  
- 自动回复短信  
- 上架应用商店审核材料  
- 账号体系、云端配置同步  

## 3. 用户流程

1. 安装并打开 App  
2. 授予短信、通知权限（必要时引导关闭电池优化）  
3. 填写 Webhook URL，维护关键词列表，打开「启用监听」「验证码识别」  
4. 收到命中短信后：通知 + 日志 + Webhook  
5. 可用「发送测试 Webhook」不依赖真短信做联调  

## 4. 界面（单 Activity）

| 区域 | 内容 |
|------|------|
| 权限状态 | 短信 / 通知是否已授予；一键申请 |
| Webhook | URL 输入；测试发送按钮 |
| 关键词 | 列表增删；默认：`验证码`、`校验码`、`ALARM` |
| 开关 | 启用监听；启用验证码识别 |
| 事件日志 | 时间、SIM 槽位/名称、发件人、命中原因、是否抽出验证码、Webhook HTTP 结果 |

## 5. 匹配规则

**关键词**：任一关键词在短信正文中**包含即命中**（大小写不敏感可配置，默认不敏感）。

**验证码识别**（开关开启时）：

- 正文含「验证码」「校验码」「动态码」等提示词，**且**  
- 能抽出 4–8 位连续数字  

命中后：`code` 填提取值；`body` 仍带原文摘要。

**去重（简版）**：同一发件人 + 同一正文 + 短时间窗口（如 5 秒）内不重复触发，避免部分机型双广播。

## 6. Webhook Payload

飞书自定义机器人可用 `text` 类型；同时附带结构化字段便于以后扩展。

示例（飞书 text）：

```json
{
  "msg_type": "text",
  "content": {
    "text": "【SMS命中】SIM1(电信)\n发件人: 10086\n验证码: 123456\n关键词: 验证码\n摘要: 您的验证码是123456，5分钟内有效"
  }
}
```

内部事件模型建议字段：

- `time`：ISO 或本地格式化时间  
- `from`：发件人号码  
- `body`：原文（日志可截断展示）  
- `matchedKeyword`：命中的关键词（若有）  
- `code`：提取的验证码（若有）  
- `simSlot`：卡槽（0/1 → 展示 SIM1/SIM2）  
- `simName`：运营商或用户设置的卡名（能取到则填）  
- `subscriptionId`：系统订阅 ID  

## 7. 双卡识别

Android 在 `SMS_RECEIVED` Intent 中可携带 subscription 相关 extra（如 `subscription` / subscription index）。实现时：

1. 从 Intent 读取 `subscriptionId`（读不到则标记「未知」）  
2. 用 `SubscriptionManager` 映射：`simSlotIndex`、`displayName`、`carrierName`  
3. 通知、日志、Webhook 正文中展示，例如：`SIM1 · 中国电信`

限制：

- 部分 ROM / 空卡槽 / 权限不足时可能只有 subscriptionId 或显示「未知」  
- 需要 `READ_PHONE_STATE`（或按目标 SDK 要求的等价权限）才能读完整卡信息；设计中纳入该权限并在 UI 说明用途  

## 8. 技术选型

- 语言：Kotlin  
- UI：单 Activity + XML 或简单 Compose（实现时选仓库更省事的一种）  
- 最低 SDK：26；目标 SDK：34+  
- 短信：`BroadcastReceiver` + `SMS_RECEIVED`  
- 网络：OkHttp 或系统 `HttpURLConnection`（后台线程 POST）  
- 存储：`SharedPreferences` / DataStore 保存 URL、关键词、开关  

## 9. 权限

| 权限 | 用途 |
|------|------|
| `RECEIVE_SMS` | 实时接收短信广播 |
| `READ_SMS` | 兜底/兼容部分机型 |
| `POST_NOTIFICATIONS`（API 33+） | 命中通知 |
| `READ_PHONE_STATE` / 订阅信息相关 | 双卡槽位与卡名 |
| `INTERNET` | Webhook |

另：UI 文案提示用户将 App 加入电池白名单，降低漏报概率。

## 10. 成功标准（测试验收）

1. 单卡手机：含关键词短信到达后 2 秒内出现通知，Webhook 收到请求  
2. 验证码短信：payload/通知中能看到抽出的数字  
3. 双卡手机：能区分 SIM1/SIM2（或至少给出 subscriptionId）；取不到时明确显示「未知」而非崩溃  
4. 「测试 Webhook」可单独验证网络与飞书机器人配置  
5. 关闭「启用监听」后不再触发  

## 11. 风险

- 国产 ROM 杀后台导致漏监听  
- Google/厂商对短信权限收紧，调试机需手动授权  
- 飞书机器人需正确 URL 与网络可达  
- 验证码正则无法覆盖所有模板，可后续加规则  

## 12. 实现顺序建议

1. 工程脚手架 + 权限申请页  
2. 短信 Receiver + 日志 UI  
3. 关键词 / 验证码匹配  
4. Webhook + 测试按钮  
5. 双卡信息展示  
6. 真机双卡与飞书联调说明（README）  
