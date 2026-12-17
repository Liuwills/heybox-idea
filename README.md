# HeyBox Forum — IntelliJ IDEA 插件

在 IntelliJ IDEA 工具窗口里浏览小黑盒论坛（HeyBox）。基于 [WenfuRainbow/heybox](https://github.com/WenfuRainbow/heybox)（VS Code 扩展）移植改写，使用 Java + JCEF 实现，不依赖 Node 运行时。

## 功能

- **推荐 / 板块 / 板块帖子 / 搜索 / 云端收藏 / 消息中心**（评论与回复、获赞、关注、@我、官方消息、游戏优惠）
- **帖子详情**：正文富文本、图片、评论与嵌套回复懒加载、收藏/取消收藏、复制链接、在浏览器打开原帖
- **评论区链接**：评论中的帖子引用链接（`heybox://` / `openLink`）可点击跳转到对应帖子；游戏标签只显示游戏图标与名称，不可点击跳转
- **登录**：小黑盒 App 扫码登录（二维码在插件内生成），或粘贴浏览器 Cookie 登录；凭证保存在 IDE 的 PasswordSafe 中
- **阅读历史与续读**：记录最近浏览的帖子、阅读位置与上次浏览的帖子
- **消息轮询与提醒**：定时检查新消息（评论/获赞/关注/@我/官方/优惠），通过 IDE 气泡通知提醒
- **隐身模式**：隐藏头像与点赞数，工具窗口标题伪装为 `README.md`
- **简约模式**：列表隐藏摘要与元信息
- **主题**：跟随 IDE / 暗色 / 亮色；正文图片缩放比例（5%–100%）
- **代理**：支持为 API 请求配置 HTTP 代理与 webVersion

### 图片显示策略（本移植的重点改动）

1. **默认不显示图片**：`Settings | Tools | HeyBox Forum` → “在正文与预览中显示图片（默认关闭）”，默认关闭。
2. **正文**：关闭时不创建 `<img>`、不请求图片；每个图片位置显示“🖼 图片已隐藏 · 点击显示”占位条和一个“预览”入口。
   - 点击占位条 → 显示该图片；
   - 再次点击已显示的图片 → 隐藏图片，回到占位条；
   - 展开状态在本次帖子阅读内保持（切换阅读设置等重渲染不会丢失）。
3. **预览（图片查看器）**：默认同样只显示“预览已隐藏图片 · 点击显示”占位，不加载图片。
   - 点击占位 → 显示图片；点击图片 → 再次隐藏；
   - 支持上一张/下一张、加载原图、状态提示，`Esc` 关闭、`←/→` 切换。
4. **开启配置后**：正文图片直接显示，点击图片打开查看器（查看器内图片直接可见，点击仍可隐藏/再显示）；头像也恢复显示原图。也可点击正文顶部工具栏的 🖼 按钮快速开关。

## 构建

环境要求：

- IntelliJ IDEA 2026.3（本地构建使用 `local("C:/Program Files/JetBrains/IntelliJ IDEA 2026.3.0.1")`，内置 JBR 21+，构建脚本兼容 Java 21）
- Gradle 9.x（IDEA 自带 Gradle、本机 Gradle 9 或 `gradle wrapper` 均可）

```bash
cd heybox-idea
export JAVA_HOME="/c/Program Files/JetBrains/IntelliJ IDEA 2026.3.0.1/jbr"   # Git Bash 下示例
gradle test          # 运行离线单元测试（签名、Cookie、消息状态）
gradle buildPlugin   # 生成 build/distributions/heybox-idea-0.1.0.zip
gradle runIde        # 启动沙箱 IDE 试用插件
```

> 若本机 IDEA 安装路径不同，请修改 `build.gradle.kts` 中的 `local("...")`。

## 安装

`Settings | Plugins | ⚙ | Install Plugin from Disk...`，选择 `build/distributions/heybox-idea-0.1.0.zip`，重启 IDE。之后在右侧工具栏找到 **HeyBox** 工具窗口。

## 使用

首次打开会提示登录：点击“扫码登录”用小黑盒 App 扫码，或“粘贴 Cookie”粘贴浏览器中的 `cookie` 请求头。登录成功后即可加载推荐流。左侧菜单（☰）可切换推荐/板块/收藏/消息，打开最近浏览、头像/隐身/简约/消息提醒开关、主题与“打开设置”。

## 目录结构

```
heybox-idea/
├─ build.gradle.kts / settings.gradle.kts
└─ src/
   ├─ main/
   │  ├─ java/com/heybox/idea/
   │  │  ├─ HeyBoxPanel.java            JCEF 页面 + Java↔JS 桥（__heyboxSend / __heyboxReceive）
   │  │  ├─ HeyBoxToolWindowFactory.java 工具窗口工厂
   │  │  ├─ HtmlAssets.java             内联 web 资源生成单页 HTML
   │  │  ├─ core/                       签名、HTTP 客户端、异常、消息状态、二维码、业务服务 HeyBoxService
   │  │  └─ settings/                   持久化设置 HeyBoxSettings、设置页 HeyBoxConfigurable
   │  └─ resources/
   │     ├─ META-INF/plugin.xml
   │     ├─ icons/heybox.svg、messages/HeyBoxBundle.properties
   │     └─ web/                        index.html + app.css + app.js（全部原生 JS，无外部依赖）
   └─ test/java/com/heybox/idea/CoreLogicTest.java
```

## 说明

- 本项目为非官方开源项目，仅供学习交流；小黑盒及相关数据的权利归其权利人所有。
- 所有网络请求由 Java 侧 (`HeyBoxClient`) 发出，页面不直接访问网络（除图片资源外）。
- 依赖：`com.google.zxing:core:3.5.3`（生成登录二维码），其余均为 IntelliJ Platform 内置能力。
