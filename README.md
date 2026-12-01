# Music Player

Forge 1.20.1 的客户端音乐播放器。把你自己的音乐丢进游戏目录，M 键打开播放器播放，
播放期间原版背景音乐自动静音，停止后恢复。

## 直接用（不用编译）

**`dist/musicplayer-1.0.0.jar` 已经编译好，直接扔进 `mods` 就能用。**

这个 jar 不是手打的压缩包，是用 ForgeGradle 完整走了一遍
`compileJava → processResources → jar → reobfJar` 的产物：

- 类里的 Minecraft 方法名已经**重新混淆**成 SRG 名（`m_92147_`、`m_246669_`、`m_91397_`…），
  这是它能跑在正式客户端、而不是只能在开发环境跑的前提
- `META-INF/mods.toml` 是 UTF-8，中文描述不会乱码
- 26 个条目：14 个 class + 图标 + 语言文件 + pack.mcmeta

只有想改代码时才需要看下面的构建章节。

## 按 M 没反应？已经修了

第一版 jar 有个真实缺陷：**`mods.toml` 加载正常、模组列表里能看到、游戏也没崩，但按 M 完全没反应。**

根因是 Forge 按键注册的一个坑，和责任无关的三件事都是对的（模组加载了、键位注册了、`options.txt` 也该有记录）。问题出在**索引表**：

```
Forge 的 RegisterKeyMappingsEvent#register(KeyMapping)
    └─ 只做一件事：options.keyMappings = ArrayUtils.add(options.keyMappings, mapping)
       （见 forge-1.20.1-47.2.0-universal.jar 里该方法的字节码）

真正决定「按下键能不能被认出来」的是 KeyMapping.MAP 这张索引表，
它只在 KeyMapping.resetMapping() 里重建，而 resetMapping() 只在 Options 构造函数的 load() 末尾调用一次。

但 RegisterKeyMappingsEvent 是在 Options 构造完成之后才触发的
（Minecraft 构造器里：偏移 511 new Options，偏移 2050 才 ForgeHooksClient.initClientHooks）。

结果：键位进了 options.keyMappings（所以「选项-控制」里看得到、也能存盘），
但 MAP 里没有它 → KeyMapping.click() 查不到 → clickCount 永远是 0 → consumeClick() 永远 false。
```

修了两处，互相独立，任一条路通都能用：

1. **注册后补一次 `KeyMapping.resetMapping()`**，让索引表把新键位纳进去（顺带让「控制」界面里的冲突检测也正常）。
2. **M 键改走 `InputEvent.Key` 原始按键事件**，不再依赖 `consumeClick()`。这条路径直接从键盘回调拿事件，索引表坏了也不影响。

另外加了个兜底命令：**游戏里输入 `/music` 也能打开播放器**，用来判断问题到底出在键位还是界面。

运行验证（开发客户端，日志实测）：

```
[MusicPlayer] 已加载，按 M 打开播放器
[MusicPlayer] 已注册键位 key.musicplayer.open (M)，当前键位总数 35
[MusicPlayer] 打开播放器          ← 真实按键触发
```

## 功能

- 支持 **.ogg（Vorbis）**、**.wav**、**.mp3**（内置 JLayer 解码），任意采样率、单/双声道
- 列表、播放 / 暂停 / 停止、上一首 / 下一首、拖动进度条、独立音量、点行即播
- **三种播放模式**：列表循环 / 单曲循环 / 随机播放，点界面右上角模式按钮切换，选择会记在
  `musicplayer/playmode.txt` 里，下次启动沿用
- **歌名搜索**：列表上方输入关键词即时过滤（不区分大小写，按曲名包含匹配），回车直接播第一条；
  搜索状态下点列表任意一行会先退出输入框，再按 M 才是关闭窗口
- **「打开文件夹」** 直接弹出资源管理器定位到歌单目录，拖文件进去再点「刷新列表」
- **「复制路径」** 把绝对路径塞进剪贴板（PCL 版本隔离时找目录用）
- **M 键是开关**：按一下打开，再按一下关掉；ESC 也能关（M 可以在「选项 → 控制」里改键）
- 播放时把原版「音乐」音量通道压到 0（原版音乐静音），并立即掐掉正在响的那首；
  停止播放或退出世界时**原样恢复**你的音量设置

`.m4a` / `.flac` / `.aac` / `.wma` 不支持（没有可用的纯 Java 解码器），导入时会明确提示。

## 构建

改完代码要重新出 jar 时，需要一个 Forge MDK 骨架（提供 `gradlew` 和 wrapper 二进制）：

1. 到 https://files.minecraftforge.net/net/minecraftforge/forge/index_1.20.1.html
   下载 **MDK**（1.20.1 - 47.x 的 recommended 版本），解压到 `musicplayer-mdk/`
2. 把本目录的 `build.gradle`、`gradle.properties`、`settings.gradle`、`src/`
   **覆盖**进去（保留 MDK 自带的 `gradlew`、`gradlew.bat`、`gradle/` 文件夹）
3. 确认本机装了 **JDK 17**（1.20.1 必须是 17，不是 21）
4. 如果 MDK 版本和 `gradle.properties` 里的 `forge_version` 不一致，改成你下载的那个

然后：

```bash
# 开发调试，直接启动带模组的客户端（会下载原版资源，首次较慢）
./gradlew runClient        # Windows 用 gradlew.bat runClient

# 打包
./gradlew build
```

产物：`build/libs/musicplayer-1.0.0.jar`（不要选带 `-sources` 的那个）。

### 这个项目在 Windows 上踩过的两个坑（已在 build.gradle 里修好）

| 现象 | 原因 | 修法 |
|---|---|---|
| PCL 里模组名和描述全是乱码/问号 | 中文 Windows 的默认字符集是 GBK，`processResources` 按平台默认编码处理 `mods.toml`，把 UTF-8 的中文写坏了 | `filteringCharset = 'UTF-8'` |
| jar 能编译、装进 PCL 启动就崩 | 少了 `reobfJar`，类里还是开发期的官方方法名，正式客户端认不出来 | `tasks.named('jar') { finalizedBy 'reobfJar' }` |

另外首次构建如果卡在 `Downloading gradle-8.1.1-bin.zip` 不动，是 `services.gradle.org`
在国内被限速。两个办法：把 `gradle/wrapper/gradle-wrapper.properties` 里的
`distributionUrl` 换成 `https://mirrors.cloud.tencent.com/gradle/gradle-8.1.1-bin.zip`，
或者直接用国内镜像下好 zip 解压，用 `bin/gradle build` 代替 `gradlew build`。
Maven 依赖已在 `build.gradle` 里配了阿里云镜像。

## 装进 PCL

**模组本身不需要为 PCL 做任何适配** —— PCL 只是启动器，加载的是标准 Forge 模组。
但有三处容易踩，已经处理好了：

| 项目 | 处理方式 |
|---|---|
| PCL 模组列表只显示文件名 | `mods.toml` 补齐 `displayName` / `description` / `authors` / `credits`，并挂上 `logoFile="icon.png"` |
| 联机被服务器模组校验踢出 | `displayTest="IGNORE_ALL_VERSION"`，纯客户端模组不参与握手 |
| 版本隔离导致找不到歌曲目录 | 播放器空列表时**直接显示绝对路径**，不再只写「游戏目录」 |

安装步骤：

1. PCL 版本列表 → 右键你的 `1.20.1-Forge_47.x` → **打开版本文件夹**
2. 进 `mods`（PCL2 默认开**版本隔离**；没开隔离的版本，`mods` 在 `.minecraft` 根目录）
3. 把 `dist/musicplayer-1.0.0.jar` 丢进去 —— **别解压、别改后缀、别选 `-sources`**
4. 启动，游戏里按 M

兼容性：`mods.toml` 里 `loaderVersion="[47,)"`、`versionRange="[1.20.1,1.21)"`，
所以 PCL 里任意 **1.20.1 + Forge 47.x** 都能用，不需要和开发时那个 47.2.0 完全一致。

两个提醒：

- **测试时 mods 里只留这一个 mod**。别的模组报错时 PCL 崩溃窗口能指名道姓，先排除干扰项。
- **歌单跟着版本走**。版本隔离下歌曲目录是 `versions/<版本名>/musicplayer/songs`，
  换版本想沿用歌单，把整个 `musicplayer` 文件夹复制过去就行。

## 使用

1. 进游戏后按 **M**（可在「选项 → 控制 → 按键绑定 → 音乐播放器」里改）
   - 如果 M 被别的模组占了、或者按了没反应，直接输 **`/music`** 命令打开
2. 点 **「打开文件夹」** —— 会直接弹出系统资源管理器，定位到歌曲目录
3. 把 `.ogg` / `.wav` / `.mp3` 拖进这个文件夹（可以整张专辑的文件夹一起拖，递归 3 层）
4. 回到游戏点 **「刷新列表」**，歌名出现后点一下就能播
5. 歌太多就用上方的搜索框输入歌名片段，列表会边打边过滤；回车播第一条
6. 右上角按钮切换 **列表循环 / 单曲循环 / 随机播放**
7. 歌曲目录：`<游戏目录>/musicplayer/songs/`

> PCL 默认开着版本隔离，所以实际路径是
> `D:\.minecraft\versions\<版本名>\musicplayer\songs`。
> 找不到就点「复制路径」，路径会进剪贴板，粘到资源管理器地址栏即可。

### 支持的格式

| 格式 | 解码方式 | 说明 |
|---|---|---|
| `.ogg` | stb_vorbis（和原版同款） | 最推荐，体积小、无依赖 |
| `.wav` | javax.sound | 任意采样率、单/双声道都行，但文件大 |
| `.mp3` | **JLayer**（内嵌，纯 Java） | 直接能放，不需要转码 |

`.m4a` / `.flac` / `.aac` 不支持，导入时会明确提示。

### 关于 JLayer（LGPL）

MP3 解码用的是 [JLayer](https://javazoom.net/javalayer/javalayer.html)，LGPL 2.1，
已合并进 jar（`javazoom/jl/**`，约 140 KB）。**自己用、小范围分发没问题**；
如果要发布到 Modrinth / CurseForge，建议在页面里注明 "bundles JLayer (LGPL-2.1)" 并附源码链接。

如果不想带这个依赖，删掉 `libs/jlayer-1.0.1.jar` 和 `build.gradle` 里那两处引用即可，
OGG / WAV 功能不受影响。

## 代码结构

**只有一个 Java 文件**：`src/main/java/com/musicplayer/MusicPlayerMod.java`（约 1060 行）。
最外层是 `@Mod` 入口类，其余全部是它的静态内部类，按功能分区：

```
MusicPlayerMod                     入口 + 日志，构造器里判断 Dist.CLIENT 再初始化
├── Keys                           M 键
├── ClientModBus                   MOD 总线：注册键位
├── ClientForgeBus                 FORGE 总线：每帧 tick / 开界面 / 退出世界收尾
├── Muter                          压住原版音乐音量通道，可恢复
├── Track                          单曲元数据 + mm:ss 格式化
├── Decoder                        OGG(stb_vorbis) / WAV(javax.sound) → 16bit PCM
│   └── Decoded                    解码结果载体（持有 direct ShortBuffer）
├── Library                        目录扫描 / 导入 / 时长探测（后台线程）
├── Engine                         OpenAL 音源：播放、暂停、seek、音量、自动下一首
│   └── State                      IDLE / LOADING / PLAYING / PAUSED
└── PlayerScreen                   界面
    └── VolumeSlider              音量滑条
```

单文件带来的两个实际约束，写的时候已经处理好了：

- 一个 `.java` 只能有一个 public 顶层类，所以 `@Mod` 类独占 public，其余全部是 `public static` 内部类；
  内部类的好处是能被外部类反射/直接引用，同时**延迟加载** —— 专用服务器启动时不会去加载
  `PlayerScreen` 这些客户端类，不报 `NoClassDefFoundError`。
- 所有客户端初始化都收在构造器的 `if (FMLEnvironment.dist == Dist.CLIENT)` 里，
  而不是用 `@Mod.EventBusSubscriber` 注解（注解会把类加载提前，单文件下反而更容易踩到服务端崩溃）。

### 几个实现要点

- **为什么不走原版 SoundEngine**：原版只能播资源包里的 OGG，运行时插文件很别扭。
  自己开 OpenAL 音源（`AL10`）反而更简单，还能随意 seek 和调音量。
- **线程规则**：OpenAL 上下文属于客户端主线程，所有 AL 调用都在主线程；
  只有解码丢给 `MusicPlayer-Decoder` 单线程池，解完通过 `Minecraft.execute` 回主线程上传。
  `generation` 计数器用来丢弃切歌后过期的解码结果。
- **怎么「取代」原版音乐**：不解包、不改类。原版音乐走 `SoundSource.MUSIC`，
  播放前把该通道音量设为 0 并 `MusicManager.stopPlaying()`，我们的音源独立发声。
  我们的音量只跟「主音量 × 播放器滑条」走，**不乘**被压下去的原版音乐音量——
  否则本来就把原版音乐设成 0 的玩家会永远听不到歌。
- **音源是 2D 的**：`AL_SOURCE_RELATIVE = true` + 位置在原点，避免距离衰减。

## 图标

`src/main/resources/icon.png`（256×256，深色圆角方块 + 三根均衡器条），
由 `tools/make_icon.py` 生成，不依赖任何第三方库：

```bash
python tools/make_icon.py
```

想换配色就改脚本顶部的 `BG` / `EDGE` / `ACCENT`，改完重跑一次。
`mods.toml` 里的 `logoFile="icon.png"` 指向它，PCL 和 Forge 的模组列表都会显示这个图。

## 验证情况

| 项目 | 结果 |
|---|---|
| 用 Forge 1.20.1-47.2.0 + JDK 17 + Gradle 8.1.1 编译 | 通过（`BUILD SUCCESSFUL`） |
| `reobfJar` 重混淆 | 通过（反编译确认全是 SRG 名，无残留官方名） |
| `mods.toml` 结构 / 依赖 / 图标 / 语言文件 | 通过（TOML 解析正常，中文 UTF-8 正确） |
| 开发客户端实际启动（Forge 47.2.0，真实 OpenAL 设备） | 通过，无异常 |
| 键位注册 | 通过（日志：`已注册键位 ... 当前键位总数 35`） |
| **按 M 打开播放器** | 通过（日志出现 `打开播放器`，界面 init 触发了歌单扫描） |
| 界面渲染 | 通过（`PlayerScreen` 构造 + init 未抛异常） |
| 游戏内实际听感（播放、seek、音量、静音原版音乐） | **还没测**，需要你在客户端里跑一遍 |

首次编译只报过 1 处错误：`AL_SAMPLE_OFFSET` 是 OpenAL 1.1 的常量，属于 `AL11` 而不是 `AL10`，
改成 `AL11.AL_SAMPLE_OFFSET` 后通过。

## 已知限制

- 整首歌一次性解码进内存。实测一首 4 分 12 秒的 MP3 → **42 MB direct buffer**，解码 1.2 秒。
  上传给 OpenAL 后立刻 `memFree`，切歌时 `alDeleteBuffers`，不会累积泄漏；但超长音频（>20 分钟）会吃内存
- 只支持客户端，多人服里各人听各人的，不干扰别人
- 音乐播放不受原版「背景音乐」的淡入淡出控制，切歌是硬切
- 「打开文件夹」依赖 `explorer.exe`（Windows）；其它平台自动降级到 AWT Desktop，再失败就把路径塞进剪贴板
- **不再使用 JFileChooser**：它在 MC 里 parent 为 null，对话框会弹到游戏窗口背后，玩家以为「点了没反应」
