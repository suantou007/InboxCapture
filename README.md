# 灵感 · InboxCapture

刷到值得留的视频或文章，复制链接，顺手记下你想弄懂的问题。手机收下的笔记会同步到电脑，之后可以交给 Codex 查证，整理成报告。

| ① 看到教程 | ② 手机收纳 | ③ 电脑接收 | ④ 拿到报告 |
| --- | --- | --- | --- |
| 比如在 B 站看到[西高君的 Blender 教程](https://www.bilibili.com/video/BV1T8aD6qEeg/)，复制视频链接。 | 可以直接收纳，也可以写下「这口井做成道具，近看也能用吗？」想留住画面时点相机。横屏时浮窗缩在右上角。 | 手机和 Windows 电脑配对后，笔记和可选截图会出现在所选文件夹的当天日期目录里。 | 可设置 Codex 每天凌晨 3 点复核昨天的收纳，另存报告。这次照着教程复做了水井，中景可用，推到特写时还需要修屋瓦。 |
| [观看原教程 ↗](https://www.bilibili.com/video/BV1T8aD6qEeg/) | [<img src="docs/images/capture-landscape.png" width="155" alt="手机横屏收纳浮窗">](docs/images/capture-landscape.png) [<img src="docs/images/inbox.png" width="55" alt="手机按日期排列的收纳列表">](docs/images/inbox.png) | [![电脑同步文件夹设置](docs/images/desktop-sync.png)](docs/images/desktop-sync.png) | [![原创场景与复做的水井模型对照](docs/images/well-comparison.jpg)](docs/images/well-comparison.jpg) |

```mermaid
flowchart LR
    A[复制原帖链接] --> B[手机收纳]
    B --> C[同步到电脑日期文件夹]
    C -->|启用定时复核| D[生成独立报告]
```

[配对与使用](docs/usage.md) · [构建 Android 和 Windows 客户端](README-BUILD.md) · [Codex 定时复核模板](templates/agent-scheduled-task.md)
