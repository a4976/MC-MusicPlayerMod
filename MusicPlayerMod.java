package com.musicplayer;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.logging.LogUtils;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;
import org.lwjgl.BufferUtils;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.lwjgl.stb.STBVorbis;
import org.lwjgl.stb.STBVorbisInfo;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Music Player —— Forge 1.20.1 客户端音乐播放器，全部逻辑集中在这一个文件里。
 * <p>
 * 分区：
 * <pre>
 *   1. Keys          M 键
 *   2. ClientModBus  注册键位
 *   3. ClientForgeBus 每帧 tick / 开界面 / 退出世界收尾
 *   4. Muter         压住原版音乐音量通道
 *   5. Track         单曲元数据
 *   6. Decoder       OGG(stb_vorbis) / WAV(javax.sound) → 16bit PCM
 *   7. Library       目录扫描 / 导入 / 时长探测
 *   8. Engine        OpenAL 音源：播放、暂停、seek、音量、播放模式（列表循环/单曲循环/随机）
 *   9. PlayerScreen  界面（纯色块绘制，无贴图依赖；带歌名搜索）
 * </pre>
 * 支持 .ogg / .wav / .mp3（mp3 走内置 JLayer 解码，零外部依赖）。
 * 键位走标准 KeyMapping，默认 M，玩家可在「选项 → 控制」里改。
 */
@Mod(MusicPlayerMod.MOD_ID)
public class MusicPlayerMod {

    public static final String MOD_ID = "musicplayer";
    public static final Logger LOGGER = LogUtils.getLogger();

    public MusicPlayerMod() {
        // 只在客户端初始化，专用服务器上不会加载下面任何客户端类
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientModBus.init();
            ClientForgeBus.init();
            LOGGER.info("[MusicPlayer] 已加载，按 M 打开播放器");
        }
    }

    // ==================================================================== 1. 键位

    public static class Keys {
        /** M 键在 1.20.1 原版里没有被占用。 */
        public static final KeyMapping OPEN = new KeyMapping(
                "key.musicplayer.open", GLFW.GLFW_KEY_M, "category.musicplayer");

        /** 当前绑定的物理键值（玩家在「按键绑定」里改过也能跟上）。 */
        public static int boundKey() {
            InputConstants.Key key = OPEN.getKey();
            return key == null ? GLFW.GLFW_KEY_M : key.getValue();
        }
    }

    // ==================================================================== 2~3. 事件

    /** MOD 总线：只负责注册键位。 */
    public static class ClientModBus {
        static void init() {
            FMLJavaModLoadingContext.get().getModEventBus().addListener(ClientModBus::onRegisterKeyMappings);
        }

        @SubscribeEvent
        public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
            event.register(Keys.OPEN);
            // 关键一步。Forge 的 register() 只把键位追加进 Options.keyMappings 数组，
            // 真正决定「按键能不能被认出来」的 KeyMapping.MAP 索引表并不会重建 ——
            // 它只在 Options.load() 里建过一次，而本事件是在那之后才触发的。
            // 不补这一句的后果：键位能在「选项-控制」里看到、也能存进 options.txt，
            // 但按下时 KeyMapping.click 查不到它，clickCount 永远是 0，consumeClick() 永远 false。
            KeyMapping.resetMapping();
            LOGGER.info("[MusicPlayer] 已注册键位 {} (M)，当前键位总数 {}",
                    Keys.OPEN.getName(), Minecraft.getInstance().options.keyMappings.length);
        }
    }

    /** FORGE 总线：每帧驱动播放器。 */
    public static class ClientForgeBus {
        static void init() {
            MinecraftForge.EVENT_BUS.register(ClientForgeBus.class);
        }

        /**
         * 直接把原始按键事件当作开关。
         * <p>
         * 不用 KeyMapping.consumeClick()，因为那条路依赖 MAP 索引表，任何一环没对上就完全没反应；
         * 而 InputEvent.Key 是键盘输入的原始事件，只要按键到了窗口就一定会触发，
         * 所以即使键位系统出问题，M 依然能用。按键值取自 Keys.OPEN，玩家改键后自动跟着变。
         */
        @SubscribeEvent
        public static void onKeyInput(InputEvent.Key event) {
            if (event.getAction() != GLFW.GLFW_PRESS) {
                return;
            }
            if (event.getKey() != Keys.boundKey()) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            // 播放器已经开着：这一下就是「关」
            if (mc.screen instanceof PlayerScreen panel) {
                // 但搜索框有焦点时，M 是要打的字，不能顺手把窗口关了
                if (panel.isTyping()) {
                    return;
                }
                closeScreen();
                return;
            }
            // 只拦「没有界面」和「标题界面」，避免在背包/聊天框里打字时误触
            if (mc.screen != null && !(mc.screen instanceof TitleScreen)) {
                return;
            }
            if (mc.player == null && mc.screen == null) {
                return;
            }
            openScreen();
        }

        /** 客户端命令 /music，键位失效时的兜底入口。 */
        @SubscribeEvent
        public static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
            event.getDispatcher().register(Commands.literal("music")
                    .executes(context -> {
                        openScreen();
                        return 1;
                    }));
        }

        /**
         * 同一次物理按键会先后走进两条路：先 Screen.keyPressed，再 InputEvent.Key。
         * 记录最近一次开关的时间戳，把 150ms 内的第二次调用吞掉，
         * 否则会出现「关掉 → 又被下一路打开」的抖动。
         */
        private static long lastToggleAt = 0L;

        private static boolean claimToggle() {
            long now = System.currentTimeMillis();
            if (now - lastToggleAt < 150L) {
                return false;
            }
            lastToggleAt = now;
            return true;
        }

        static void openScreen() {
            if (!claimToggle()) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen instanceof PlayerScreen) {
                return;
            }
            LOGGER.info("[MusicPlayer] 打开播放器");
            mc.setScreen(new PlayerScreen());
        }

        /** 再按一次 M 关掉面板。ESC 由 Screen 默认逻辑处理，两条路都保留。 */
        static void closeScreen() {
            if (!claimToggle()) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen instanceof PlayerScreen) {
                LOGGER.info("[MusicPlayer] 关闭播放器");
                mc.setScreen(null);
            }
        }

        @SubscribeEvent
        public static void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            Engine.tick();
        }

        @SubscribeEvent
        public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
            Engine.stop();
            Muter.restore();
        }
    }

    // ==================================================================== 4. 原版音乐

    /**
     * 「取代原版 MC 音乐」的实现核心。
     * <p>
     * 不用 Mixin 拦 MusicManager，而是把原版「音乐」音量通道临时压到 0：原版该播什么还播什么，
     * 只是听不见，所以不会出现两边抢着切歌的抖动。停止播放或退出世界时原样恢复。
     * <p>
     * 我们自己的音量只跟「主音量 × 播放器滑条」走，不乘这个被压下去的值 ——
     * 否则那些为了关掉原版 BGM 把音乐设成 0 的玩家会永远听不到歌。
     */
    public static class Muter {

        private static boolean muted = false;
        private static double savedVolume = 0.5D;

        public static boolean isMuted() {
            return muted;
        }

        public static void mute() {
            if (muted) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            savedVolume = mc.options.getSoundSourceVolume(SoundSource.MUSIC);
            mc.options.getSoundSourceOptionInstance(SoundSource.MUSIC).set(0.0D);
            // 掐掉正在响的那首，避免残余几百毫秒
            mc.getMusicManager().stopPlaying();
            muted = true;
        }

        public static void restore() {
            if (!muted) {
                return;
            }
            Minecraft.getInstance().options.getSoundSourceOptionInstance(SoundSource.MUSIC).set(savedVolume);
            muted = false;
        }
    }

    // ==================================================================== 5. 曲目

    public static class Track {

        private final Path path;
        private final String title;
        private final double duration;

        Track(Path path, String title, double duration) {
            this.path = path;
            this.title = title;
            this.duration = duration;
        }

        public Path path() {
            return path;
        }

        public String title() {
            return title;
        }

        public String durationText() {
            return formatTime(duration);
        }

        static String formatTime(double seconds) {
            if (seconds < 0 || !Double.isFinite(seconds)) {
                return "--:--";
            }
            int total = (int) seconds;
            return String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60);
        }
    }

    // ==================================================================== 6. 解码

    /** 把磁盘音频解成 OpenAL 能直接吃的 16bit PCM。 */
    public static class Decoder {

        /** pcm 是 direct buffer，用完必须由调用方 MemoryUtil.memFree 释放。 */
        public static class Decoded {
            public final ShortBuffer pcm;
            public final int sampleRate;
            public final int channels;
            public final int frames;

            Decoded(ShortBuffer pcm, int sampleRate, int channels, int frames) {
                this.pcm = pcm;
                this.sampleRate = sampleRate;
                this.channels = channels;
                this.frames = frames;
            }
        }

        static String extensionOf(Path path) {
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            int dot = name.lastIndexOf('.');
            return dot < 0 ? "" : name.substring(dot + 1);
        }

        static boolean isSupported(Path path) {
            String ext = extensionOf(path);
            return "ogg".equals(ext) || "wav".equals(ext) || "mp3".equals(ext);
        }

        static Decoded decode(Path path) throws IOException {
            String ext = extensionOf(path);
            if ("ogg".equals(ext)) {
                return decodeOgg(path);
            }
            if ("wav".equals(ext)) {
                return decodeWav(path);
            }
            if ("mp3".equals(ext)) {
                return decodeMp3(path);
            }
            if ("m4a".equals(ext) || "flac".equals(ext) || "aac".equals(ext) || "wma".equals(ext)) {
                throw new IOException("不支持 " + ext.toUpperCase(Locale.ROOT) + "，请先转成 .ogg 或 .mp3");
            }
            throw new IOException("无法识别的格式: " + ext);
        }

        /**
         * MP3 解码：走 JLayer（纯 Java，LGPL）。
         * <p>
         * 全限定名直接引用，不进 import —— 因为本类自己就叫 Decoder，
         * 而 JLayer 里也有一个 Decoder，import 会撞名。
         */
        private static Decoded decodeMp3(Path path) throws IOException {
            List<short[]> chunks = new ArrayList<>();
            int total = 0;
            int sampleRate = 44100;
            int channels = 2;
            try (java.io.InputStream in = Files.newInputStream(path)) {
                javazoom.jl.decoder.Bitstream bitstream = new javazoom.jl.decoder.Bitstream(in);
                try {
                    javazoom.jl.decoder.Decoder mp3 = new javazoom.jl.decoder.Decoder();
                    javazoom.jl.decoder.Header frame;
                    while ((frame = bitstream.readFrame()) != null) {
                        javazoom.jl.decoder.SampleBuffer samples =
                                (javazoom.jl.decoder.SampleBuffer) mp3.decodeFrame(frame, bitstream);
                        int len = samples.getBufferLength();
                        if (len > 0) {
                            short[] chunk = new short[len];
                            System.arraycopy(samples.getBuffer(), 0, chunk, 0, len);
                            chunks.add(chunk);
                            total += len;
                        }
                        sampleRate = samples.getSampleFrequency();
                        channels = samples.getChannelCount();
                        bitstream.closeFrame();
                    }
                } finally {
                    bitstream.close();
                }
            } catch (Exception e) {
                throw new IOException("MP3 解码失败：" + e.getMessage(), e);
            }
            if (total == 0) {
                throw new IOException("MP3 解码结果为空，文件可能损坏");
            }
            // 和 OGG/WAV 走同一条路：全量解到 direct buffer，由调用方负责释放
            ShortBuffer pcm = MemoryUtil.memAllocShort(total);
            try {
                for (short[] chunk : chunks) {
                    pcm.put(chunk);
                }
                pcm.flip();
            } catch (Throwable t) {
                MemoryUtil.memFree(pcm);
                throw new IOException("MP3 内存分配失败（文件可能过长）", t);
            }
            int frames = total / Math.max(1, channels);
            return new Decoded(pcm, sampleRate, channels, frames);
        }

        /** 只读头部拿时长，给列表显示用，不做完整解码。失败返回 -1。 */
        static double probeDuration(Path path) {
            String ext = extensionOf(path);
            try {
                if ("ogg".equals(ext)) {
                    byte[] raw = Files.readAllBytes(path);
                    ByteBuffer data = MemoryUtil.memAlloc(raw.length);
                    long decoder = MemoryUtil.NULL;
                    try {
                        data.put(raw).flip();
                        IntBuffer error = BufferUtils.createIntBuffer(1);
                        decoder = STBVorbis.stb_vorbis_open_memory(data, error, null);
                        if (decoder == MemoryUtil.NULL) {
                            return -1;
                        }
                        STBVorbisInfo info = STBVorbisInfo.malloc();
                        try {
                            STBVorbis.stb_vorbis_get_info(decoder, info);
                            int frames = STBVorbis.stb_vorbis_stream_length_in_samples(decoder);
                            int rate = info.sample_rate();
                            return (frames > 0 && rate > 0) ? (double) frames / rate : -1;
                        } finally {
                            info.free();
                        }
                    } finally {
                        if (decoder != MemoryUtil.NULL) {
                            STBVorbis.stb_vorbis_close(decoder);
                        }
                        MemoryUtil.memFree(data);
                    }
                }
                if ("wav".equals(ext)) {
                    try (AudioInputStream in = AudioSystem.getAudioInputStream(path.toFile())) {
                        long frames = in.getFrameLength();
                        float rate = in.getFormat().getSampleRate();
                        if (frames > 0 && rate > 0) {
                            return frames / (double) rate;
                        }
                    }
                }
                if ("mp3".equals(ext)) {
                    // 不逐帧扫（几十首歌会明显拖慢列表），用首帧比特率 + 文件大小估算
                    try (java.io.InputStream in = Files.newInputStream(path)) {
                        javazoom.jl.decoder.Bitstream bitstream = new javazoom.jl.decoder.Bitstream(in);
                        try {
                            javazoom.jl.decoder.Header frame = bitstream.readFrame();
                            if (frame != null) {
                                int kbps = frame.bitrate();
                                long bytes = Files.size(path);
                                if (kbps > 0) {
                                    return bytes * 8.0 / (kbps * 1000.0);
                                }
                            }
                        } finally {
                            bitstream.close();
                        }
                    }
                }
            } catch (Exception ignored) {
                // 读不到就当未知时长，不影响播放
            }
            return -1;
        }

        private static Decoded decodeOgg(Path path) throws IOException {
            byte[] raw = Files.readAllBytes(path);
            ByteBuffer data = MemoryUtil.memAlloc(raw.length);
            long decoder = MemoryUtil.NULL;
            try {
                data.put(raw).flip();
                IntBuffer error = BufferUtils.createIntBuffer(1);
                decoder = STBVorbis.stb_vorbis_open_memory(data, error, null);
                if (decoder == MemoryUtil.NULL) {
                    throw new IOException("OGG 解码失败（error " + error.get(0) + "），文件可能损坏");
                }
                STBVorbisInfo info = STBVorbisInfo.malloc();
                try {
                    STBVorbis.stb_vorbis_get_info(decoder, info);
                    int channels = info.channels();
                    int rate = info.sample_rate();
                    int totalFrames = STBVorbis.stb_vorbis_stream_length_in_samples(decoder);
                    if (channels <= 0 || rate <= 0) {
                        throw new IOException("OGG 头部信息异常");
                    }
                    if (totalFrames <= 0) {
                        throw new IOException("读不到 OGG 长度，请重新编码（可能缺少 granulepos）");
                    }

                    ShortBuffer pcm = MemoryUtil.memAllocShort(totalFrames * channels);
                    try {
                        // 每次最多喂 remaining/channels 帧，读满返回 0，循环自然结束
                        while (STBVorbis.stb_vorbis_get_samples_short_interleaved(decoder, channels, pcm) > 0) {
                            // 继续读
                        }
                        int written = pcm.position();
                        pcm.flip();
                        return new Decoded(pcm, rate, channels, written / channels);
                    } catch (Throwable t) {
                        MemoryUtil.memFree(pcm);
                        throw t;
                    }
                } finally {
                    info.free();
                }
            } finally {
                if (decoder != MemoryUtil.NULL) {
                    STBVorbis.stb_vorbis_close(decoder);
                }
                MemoryUtil.memFree(data);
            }
        }

        private static Decoded decodeWav(Path path) throws IOException {
            try (AudioInputStream raw = AudioSystem.getAudioInputStream(path.toFile())) {
                AudioFormat source = raw.getFormat();
                AudioFormat target = new AudioFormat(
                        AudioFormat.Encoding.PCM_SIGNED,
                        source.getSampleRate(),
                        16,
                        source.getChannels(),
                        source.getChannels() * 2,
                        source.getSampleRate(),
                        false);
                try (AudioInputStream converted = AudioSystem.getAudioInputStream(target, raw)) {
                    byte[] bytes = converted.readAllBytes();
                    int sampleCount = bytes.length / 2;
                    if (sampleCount <= 0) {
                        throw new IOException("WAV 是空的");
                    }
                    ShortBuffer pcm = MemoryUtil.memAllocShort(sampleCount);
                    ByteBuffer view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < sampleCount; i++) {
                        pcm.put(view.getShort());
                    }
                    pcm.flip();
                    int channels = target.getChannels();
                    return new Decoded(pcm, (int) target.getSampleRate(), channels, sampleCount / channels);
                }
            } catch (javax.sound.sampled.UnsupportedAudioFileException e) {
                throw new IOException("WAV 格式不受支持: " + e.getMessage());
            }
        }
    }

    // ==================================================================== 7. 曲库

    /** 扫描游戏目录下的 musicplayer/songs，导入新文件，缓存扫描结果。 */
    public static class Library {

        private static final Object LOCK = new Object();
        private static final ExecutorService SCANNER = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MusicPlayer-Scanner");
            t.setDaemon(true);
            return t;
        });

        private static volatile List<Track> cache = List.of();
        private static volatile boolean scanning = false;
        private static volatile String lastError = null;
        /** GAMEDIR 运行期不会变，算一次就够；界面每帧要显示路径，不能每帧都建目录。 */
        private static Path songsDirCache = null;

        public static Path songsDir() {
            if (songsDirCache == null) {
                Path dir = FMLPaths.GAMEDIR.get().resolve(MOD_ID).resolve("songs");
                try {
                    Files.createDirectories(dir);
                } catch (IOException e) {
                    LOGGER.warn("[MusicPlayer] 无法创建歌曲目录 {}", dir, e);
                }
                songsDirCache = dir;
            }
            return songsDirCache;
        }

        public static List<Track> tracks() {
            return cache;
        }

        public static boolean isScanning() {
            return scanning;
        }

        public static String lastError() {
            return lastError;
        }

        /** 后台重新扫描；重复调用会合并成一次。 */
        public static void refreshAsync() {
            synchronized (LOCK) {
                if (scanning) {
                    return;
                }
                scanning = true;
            }
            SCANNER.submit(() -> {
                try {
                    cache = scan();
                    lastError = null;
                } catch (Exception e) {
                    lastError = e.getMessage();
                    LOGGER.warn("[MusicPlayer] 扫描歌曲目录失败", e);
                } finally {
                    scanning = false;
                }
            });
        }

        private static List<Track> scan() throws IOException {
            Path dir = songsDir();
            List<Track> found = new ArrayList<>();
            // 递归 3 层：允许把整张专辑的文件夹直接拖进 songs/
            try (Stream<Path> stream = Files.walk(dir, 3)) {
                List<Path> files = stream
                        .filter(Files::isRegularFile)
                        .filter(Decoder::isSupported)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    String title = name.substring(0, name.lastIndexOf('.'));
                    found.add(new Track(file, title, Decoder.probeDuration(file)));
                }
            }
            LOGGER.info("[MusicPlayer] 扫到 {} 首歌", found.size());
            return List.copyOf(found);
        }

        /** 复制外部文件进歌曲目录，重名自动加 (2)、(3) 后缀。 */
        public static Path importFile(Path source) throws IOException {
            if (!Decoder.isSupported(source)) {
                throw new IOException("只支持 .ogg / .wav / .mp3：" + source.getFileName());
            }
            Path dir = songsDir();
            String fileName = source.getFileName().toString();
            String base = fileName.substring(0, fileName.lastIndexOf('.'));
            String ext = fileName.substring(fileName.lastIndexOf('.'));
            Path target = dir.resolve(fileName);
            int counter = 2;
            while (Files.exists(target)) {
                target = dir.resolve(base + " (" + counter + ")" + ext);
                counter++;
            }
            Files.copy(source, target);
            return target;
        }
    }

    // ==================================================================== 8. 引擎

    /**
     * 自己开 OpenAL 音源，不经过原版 SoundEngine。
     * 这样能完全掌控播放/暂停/拖动进度/音量，也不用往资源包体系里塞文件。
     * <p>
     * 线程约定：所有 AL 调用都在客户端主线程（OpenAL 上下文在那儿）；
     * 只有解码丢给后台线程，解完通过 Minecraft.execute 回主线程上传 buffer。
     */
    public static class Engine {

        public enum State {
            IDLE, LOADING, PLAYING, PAUSED
        }

        private static final ExecutorService DECODER = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MusicPlayer-Decoder");
            t.setDaemon(true);
            return t;
        });
        private static final IntBuffer SCRATCH = BufferUtils.createIntBuffer(1);

        private static List<Track> playlist = List.of();
        private static int index = -1;
        private static State state = State.IDLE;
        private static String status = "未播放";

        private static int source = -1;
        private static int buffer = -1;
        private static int totalFrames = 0;
        private static int sampleRate = 44100;

        private static float volume = 0.8F;
        /** 每次 load 自增，用于丢弃切歌后过期的异步解码结果。 */
        private static int generation = 0;

        /** 播放模式。单曲循环交给 OpenAL 的 AL_LOOPING 做，无缝且不用每帧判断。 */
        public enum Mode {
            LIST_LOOP("列表循环"), SINGLE_LOOP("单曲循环"), SHUFFLE("随机播放");

            public final String label;

            Mode(String label) {
                this.label = label;
            }
        }

        private static Mode mode = Mode.LIST_LOOP;
        private static final Random RNG = new Random();
        /** 随机模式的「上一首」靠它回退，最多记 64 步，避免无限增长。 */
        private static final Deque<Integer> HISTORY = new ArrayDeque<>();

        static {
            loadMode();
        }

        // ---------------------------------------------------------- 状态

        public static void setPlaylist(List<Track> tracks) {
            playlist = tracks;
            if (index >= tracks.size()) {
                index = tracks.isEmpty() ? -1 : 0;
            }
        }

        public static int index() {
            return index;
        }

        public static State state() {
            return state;
        }

        public static String status() {
            return status;
        }

        public static boolean isLoading() {
            return state == State.LOADING;
        }

        public static boolean isPlaying() {
            return state == State.PLAYING;
        }

        public static float volume() {
            return volume;
        }

        public static void setVolume(float value) {
            volume = Math.max(0.0F, Math.min(1.0F, value));
            applyGain();
        }

        public static Mode mode() {
            return mode;
        }

        /** 按「列表循环 → 单曲循环 → 随机播放」顺序切一格，返回切换后的模式。 */
        public static Mode cycleMode() {
            Mode[] all = Mode.values();
            mode = all[(mode.ordinal() + 1) % all.length];
            applyLoopFlag();
            saveMode();
            return mode;
        }

        public static void setMode(Mode value) {
            mode = value;
            applyLoopFlag();
            saveMode();
        }

        /** 当前播放曲目；没有在播返回 null。界面拿它做高亮，比拿下标可靠。 */
        public static Track track() {
            if (index < 0 || index >= playlist.size()) {
                return null;
            }
            return playlist.get(index);
        }

        // ---------------------------------------------------------- 控制

        public static void playIndex(int newIndex) {
            if (playlist.isEmpty()) {
                status = "列表是空的";
                return;
            }
            int wrapped = Math.floorMod(newIndex, playlist.size());
            if (wrapped == index && source != -1 && (state == State.PLAYING || state == State.PAUSED)) {
                resume();
                return;
            }
            index = wrapped;
            load(playlist.get(wrapped));
        }

        public static void toggle() {
            switch (state) {
                case PLAYING -> pause();
                case PAUSED -> resume();
                case LOADING -> {
                }
                default -> playIndex(index < 0 ? 0 : index);
            }
        }

        public static void pause() {
            if (source != -1 && state == State.PLAYING) {
                AL10.alSourcePause(source);
                state = State.PAUSED;
            }
        }

        public static void resume() {
            if (source != -1 && state == State.PAUSED) {
                AL10.alSourcePlay(source);
                state = State.PLAYING;
            } else if (source == -1) {
                playIndex(index < 0 ? 0 : index);
            }
        }

        public static void stop() {
            generation++;
            release();
            state = State.IDLE;
            status = "已停止";
            Muter.restore();
        }

        public static void next() {
            if (playlist.isEmpty()) {
                return;
            }
            if (mode == Mode.SHUFFLE) {
                pushHistory(index);
                playIndex(randomOther());
                return;
            }
            // 单曲循环只在「自动播完」时重复，手动点下一首仍然照常切歌
            playIndex(index + 1);
        }

        public static void previous() {
            if (playlist.isEmpty()) {
                return;
            }
            if (mode == Mode.SHUFFLE && !HISTORY.isEmpty()) {
                playIndex(HISTORY.pop());
                return;
            }
            playIndex(index <= 0 ? playlist.size() - 1 : index - 1);
        }

        /** ratio 0..1，按比例跳转。 */
        public static void seek(double ratio) {
            if (source == -1 || totalFrames <= 0) {
                return;
            }
            int frame = (int) Math.max(0, Math.min(totalFrames - 1, Math.round(ratio * totalFrames)));
            AL10.alSourcei(source, AL11.AL_SAMPLE_OFFSET, frame);
            if (state == State.PLAYING) {
                AL10.alSourcePlay(source);
            }
        }

        public static float progress() {
            if (source == -1 || totalFrames <= 0) {
                return 0.0F;
            }
            SCRATCH.clear();
            AL10.alGetSourcei(source, AL11.AL_SAMPLE_OFFSET, SCRATCH);
            float value = (float) SCRATCH.get(0) / (float) totalFrames;
            return Math.max(0.0F, Math.min(1.0F, value));
        }

        public static String positionText() {
            if (source == -1 || sampleRate <= 0) {
                return "0:00";
            }
            return Track.formatTime(progress() * (double) totalFrames / sampleRate);
        }

        public static String durationText() {
            if (totalFrames <= 0 || sampleRate <= 0) {
                return "--:--";
            }
            return Track.formatTime((double) totalFrames / sampleRate);
        }

        /** 由 ClientForgeBus 每帧调用：处理播完自动下一首、音量跟随滑条。 */
        public static void tick() {
            // 扫描是异步的：界面刚打开时列表可能还是空的，这里把新扫到的列表同步进来，
            // 否则先按「播放」会只看到「列表是空的」。Library 每次重扫都会换一个新 List 实例，
            // 所以直接用引用比较就够，不用每帧复制。
            List<Track> latest = Library.tracks();
            if (latest != playlist) {
                setPlaylist(latest);
            }
            if (source == -1 && state == State.IDLE && Muter.isMuted()) {
                // 兜底：没有任何音源在播却还压着原版音量，立刻恢复
                Muter.restore();
            }
            if (source != -1 && state == State.PLAYING) {
                SCRATCH.clear();
                AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE, SCRATCH);
                if (SCRATCH.get(0) == AL10.AL_STOPPED) {
                    // 一首自然播完：交给播放模式决定下一首
                    release();
                    advance();
                    return;
                }
                applyGain();
            }
        }

        /** 自动播完之后去哪：列表循环顺延、单曲循环重来、随机抽一首。 */
        private static void advance() {
            if (playlist.isEmpty()) {
                state = State.IDLE;
                status = "播放结束";
                Muter.restore();
                return;
            }
            switch (mode) {
                case SINGLE_LOOP -> {
                    // 正常情况下 AL_LOOPING 已经接管，走不到这里；
                    // 万一循环标志没生效，至少不会跳到下一首
                    playIndex(index);
                }
                case SHUFFLE -> {
                    pushHistory(index);
                    playIndex(randomOther());
                }
                default -> playIndex(index + 1);
            }
        }

        private static void pushHistory(int value) {
            if (value < 0) {
                return;
            }
            HISTORY.push(value);
            while (HISTORY.size() > 64) {
                HISTORY.removeLast();
            }
        }

        /** 随机挑一首「不是当前这首」；只有一首时就是它自己。 */
        private static int randomOther() {
            int size = playlist.size();
            if (size <= 1) {
                return 0;
            }
            int pick;
            do {
                pick = RNG.nextInt(size);
            } while (pick == index);
            return pick;
        }

        // ---------------------------------------------------------- 内部

        private static void load(Track track) {
            release();
            int myGeneration = ++generation;
            state = State.LOADING;
            status = "载入中 · " + track.title();

            DECODER.submit(() -> {
                Decoder.Decoded decoded = null;
                try {
                    decoded = Decoder.decode(track.path());
                    Decoder.Decoded result = decoded;
                    Minecraft.getInstance().execute(() -> {
                        if (myGeneration != generation) {
                            MemoryUtil.memFree(result.pcm);
                            return;
                        }
                        start(result);
                    });
                    decoded = null;
                } catch (Exception e) {
                    LOGGER.warn("[MusicPlayer] 解码失败 {}", track.path(), e);
                    String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    Minecraft.getInstance().execute(() -> {
                        if (myGeneration != generation) {
                            return;
                        }
                        state = State.IDLE;
                        status = message;
                        Muter.restore();
                    });
                } finally {
                    if (decoded != null) {
                        MemoryUtil.memFree(decoded.pcm);
                    }
                }
            });
        }

        private static void start(Decoder.Decoded audio) {
            int newBuffer = AL10.alGenBuffers();
            int format = audio.channels == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;
            AL10.alBufferData(newBuffer, format, audio.pcm, audio.sampleRate);
            MemoryUtil.memFree(audio.pcm);

            int newSource = AL10.alGenSources();
            AL10.alSourcei(newSource, AL10.AL_BUFFER, newBuffer);
            // SOURCE_RELATIVE + 原点 = 没有距离衰减的 2D 声音
            AL10.alSourcei(newSource, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
            AL10.alSource3f(newSource, AL10.AL_POSITION, 0.0F, 0.0F, 0.0F);

            buffer = newBuffer;
            source = newSource;
            totalFrames = audio.frames;
            sampleRate = audio.sampleRate;

            Muter.mute();
            applyLoopFlag();
            AL10.alSourcef(newSource, AL10.AL_GAIN, gain());
            AL10.alSourcePlay(newSource);

            state = State.PLAYING;
            status = currentTitle();
        }

        private static String currentTitle() {
            if (index < 0 || index >= playlist.size()) {
                return "未知曲目";
            }
            return playlist.get(index).title();
        }

        private static float gain() {
            float master = Minecraft.getInstance().options.getSoundSourceVolume(SoundSource.MASTER);
            return Math.max(0.0F, Math.min(1.0F, master * volume));
        }

        private static void applyGain() {
            if (source != -1) {
                AL10.alSourcef(source, AL10.AL_GAIN, gain());
            }
        }

        /**
         * 单曲循环直接让 OpenAL 在缓冲区末尾绕回开头，避免每秒几十次的状态轮询，
         * 也不会在循环缝隙里闪一下静音。切模式时要重新设置一次，否则会一直循环下去。
         */
        private static void applyLoopFlag() {
            if (source != -1) {
                AL10.alSourcei(source, AL10.AL_LOOPING,
                        mode == Mode.SINGLE_LOOP ? AL10.AL_TRUE : AL10.AL_FALSE);
            }
        }

        // ---------------------------------------------------------- 模式记忆

        /** 模式和歌曲目录挨着放：gamedir/musicplayer/playmode.txt */
        private static Path modeFile() {
            return Library.songsDir().getParent().resolve("playmode.txt");
        }

        private static void loadMode() {
            try {
                Path file = modeFile();
                if (!Files.isRegularFile(file)) {
                    return;
                }
                String saved = Files.readString(file).trim();
                for (Mode candidate : Mode.values()) {
                    if (candidate.name().equals(saved)) {
                        mode = candidate;
                        return;
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("[MusicPlayer] 读取播放模式失败", e);
            }
        }

        private static void saveMode() {
            try {
                Files.writeString(modeFile(), mode.name());
            } catch (Exception e) {
                LOGGER.debug("[MusicPlayer] 保存播放模式失败", e);
            }
        }

        private static void release() {
            if (source != -1) {
                AL10.alSourceStop(source);
                AL10.alSourcei(source, AL10.AL_BUFFER, 0);
                AL10.alDeleteSources(source);
                source = -1;
            }
            if (buffer != -1) {
                AL10.alDeleteBuffers(buffer);
                buffer = -1;
            }
            totalFrames = 0;
        }
    }

    // ==================================================================== 9. 界面

    /** 播放器界面。全部用色块绘制，不依赖任何贴图资源。 */
    public static class PlayerScreen extends Screen {

        private static final int PANEL_W = 360;
        /** 理想高度；窗口太矮时会自动压缩列表，见 init()。 */
        private static final int PANEL_H = 258;
        private static final int ROW_H = 13;
        private static final int SEARCH_H = 16;

        private static final int COL_PANEL = 0xF0141418;
        private static final int COL_PANEL_EDGE = 0xFF2E2E36;
        private static final int COL_LIST = 0x66000000;
        private static final int COL_ROW_ALT = 0x14FFFFFF;
        private static final int COL_ROW_SELECTED = 0x5A3FA97F;
        private static final int COL_BAR_BG = 0x55FFFFFF;
        private static final int COL_BAR = 0xFF3FBF8F;
        private static final int COL_ACCENT = 0xFF8FE3B8;
        private static final int COL_TEXT = 0xFFFFFFFF;
        private static final int COL_TEXT_DIM = 0xFFA6A6B2;

        /** 本次游戏只自动扫一次目录，之后靠「刷新列表」手动触发。 */
        private static boolean autoScanned = false;

        private int x0;
        private int y0;
        private int panelH;
        private int listX;
        private int listY;
        private int listW;
        private int listH;
        private int barX;
        private int barY;
        private int barW;
        private int barH;
        private int scroll;
        private Button playButton;
        private Button modeButton;
        private EditBox searchBox;
        /** 搜索过滤结果缓存：只有歌单换过或关键词变了才重算，避免每帧重建 List。 */
        private List<Track> view = List.of();
        private List<Track> viewSource;
        private String viewQuery;
        /** 界面内提示。不能用聊天栏——播放器开着时聊天栏被面板挡住。 */
        private String hint;
        private long hintAt;

        public PlayerScreen() {
            super(Component.literal("音乐播放器"));
        }

        /**
         * 面板开着时再按一次 M 直接关掉。
         * 走这条是因为界面打开后按键先派发给 Screen，原始按键事件在它之后才到；
         * 两路都调同一个带时间窗保护的开关，所以不会出现「关了又被打开」。
         * ESC 不拦，继续交给 Screen 的默认逻辑。
         */
        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (isTyping()) {
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    // 搜索中第一次 ESC 只退出输入框，再按一次才关面板
                    searchBox.setFocused(false);
                    return true;
                }
                if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                    playFirstVisible();
                    return true;
                }
                super.keyPressed(keyCode, scanCode, modifiers);
                // 打字期间把按键全吞掉：不然打个 "M" 就会把整个面板关掉
                return true;
            }
            if (keyCode == Keys.boundKey()) {
                ClientForgeBus.closeScreen();
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }

        /** 搜索框有没有焦点。原始按键事件也要问这个，否则打字时会误触开关。 */
        boolean isTyping() {
            return searchBox != null && searchBox.isFocused();
        }

        /** 回车：直接播过滤后的第一首，省得再拿鼠标点。 */
        private void playFirstVisible() {
            List<Track> tracks = view();
            if (tracks.isEmpty()) {
                setHint("没有匹配的歌曲");
                return;
            }
            Engine.playIndex(indexOf(Library.tracks(), tracks.get(0)));
        }

        @Override
        protected void init() {
            // 面板高度随窗口收缩：小窗口/高 GUI 缩放时不会顶出屏幕，列表跟着变矮
            panelH = Math.min(PANEL_H, height - 8);
            x0 = (width - PANEL_W) / 2;
            y0 = (height - panelH) / 2;

            int bx = x0 + 8;
            int searchW = PANEL_W - 16 - 84;

            // 搜索框：按歌名/文件名做包含匹配，边打边过滤
            searchBox = new EditBox(font, bx, y0 + 22, searchW, SEARCH_H, Component.literal("搜索歌名"));
            searchBox.setMaxLength(40);
            searchBox.setHint(Component.literal("搜索歌名…"));
            searchBox.setResponder(text -> scroll = 0);
            addRenderableWidget(searchBox);

            modeButton = addRenderableWidget(Button.builder(Component.literal(Engine.mode().label), b -> {
                Engine.Mode next = Engine.cycleMode();
                b.setMessage(Component.literal(next.label));
                setHint("播放模式：" + next.label);
            }).bounds(bx + searchW + 4, y0 + 21, 80, 18).build());

            listX = bx;
            listY = y0 + 44;
            listW = PANEL_W - 16;
            listH = Math.max(ROW_H * 4, panelH - 136);

            barX = bx;
            // +13 是给列表下面那行「匹配 n 首 / x-y」留位置，别让计数文字压在进度条上
            barY = listY + listH + 13;
            barW = listW;
            barH = 5;

            int by = barY + 20;
            playButton = addRenderableWidget(Button.builder(Component.literal("播放"), b -> Engine.toggle())
                    .bounds(bx, by, 62, 20).build());
            addRenderableWidget(Button.builder(Component.literal("上一首"), b -> Engine.previous())
                    .bounds(bx + 66, by, 50, 20).build());
            addRenderableWidget(Button.builder(Component.literal("下一首"), b -> Engine.next())
                    .bounds(bx + 120, by, 50, 20).build());
            addRenderableWidget(Button.builder(Component.literal("停止"), b -> Engine.stop())
                    .bounds(bx + 174, by, 44, 20).build());
            // 主入口：直接开资源管理器，拖文件进去
            addRenderableWidget(Button.builder(Component.literal("打开文件夹"), b -> openFolder())
                    .bounds(bx + 222, by, listW - 222, 20).build());

            int vy = by + 24;
            addRenderableWidget(new VolumeSlider(bx, vy, 148, 20, Engine.volume()));
            addRenderableWidget(Button.builder(Component.literal("刷新列表"), b -> {
                Library.refreshAsync();
                setHint("正在重新扫描歌单…");
            }).bounds(bx + 152, vy, 66, 20).build());
            addRenderableWidget(Button.builder(Component.literal("复制路径"), b -> {
                String path = Library.songsDir().toAbsolutePath().toString();
                copyToClipboard(path);
                setHint("路径已复制到剪贴板，粘贴到资源管理器地址栏即可");
            }).bounds(bx + 222, vy, listW - 222, 20).build());

            if (!autoScanned) {
                autoScanned = true;
                Library.refreshAsync();
            }
            Engine.setPlaylist(Library.tracks());
        }

        /**
         * 过滤后的歌单。搜索为空时直接返回原列表（同一个引用），
         * 否则按「曲名包含关键词」筛一遍，并缓存结果——渲染每帧都会问，不能每次新建。
         */
        private List<Track> view() {
            List<Track> all = Library.tracks();
            String query = searchBox == null ? "" : searchBox.getValue().trim();
            if (all == viewSource && query.equals(viewQuery)) {
                return view;
            }
            if (query.isEmpty()) {
                view = all;
            } else {
                String needle = query.toLowerCase(Locale.ROOT);
                List<Track> matched = new ArrayList<>();
                for (Track track : all) {
                    if (track.title().toLowerCase(Locale.ROOT).contains(needle)) {
                        matched.add(track);
                    }
                }
                view = List.copyOf(matched);
            }
            viewSource = all;
            viewQuery = query;
            return view;
        }

        /** 过滤列表里的元素换回全量歌单的下标。Track 没实现 equals，只能按引用找。 */
        private static int indexOf(List<Track> all, Track target) {
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i) == target) {
                    return i;
                }
            }
            return -1;
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            graphics.fill(0, 0, width, height, 0x99000000);
            graphics.fill(x0 - 1, y0 - 1, x0 + PANEL_W + 1, y0 + panelH + 1, COL_PANEL_EDGE);
            graphics.fill(x0, y0, x0 + PANEL_W, y0 + panelH, COL_PANEL);

            graphics.drawString(font, "音乐播放器", x0 + 10, y0 + 8, COL_ACCENT, false);
            String statusText = statusText();
            graphics.drawString(font, font.plainSubstrByWidth(statusText, PANEL_W - 110),
                    x0 + 84, y0 + 8, COL_TEXT_DIM, false);

            renderList(graphics);
            renderProgress(graphics);

            if (playButton != null) {
                playButton.setMessage(Component.literal(Engine.state() == Engine.State.PLAYING ? "暂停" : "播放"));
            }
            super.render(graphics, mouseX, mouseY, partialTick);

            // 底部一行：有操作反馈就先显示它，否则显示常驻说明
            if (hint != null && System.currentTimeMillis() - hintAt < 8000L) {
                graphics.drawString(font, fit(hint, PANEL_W - 20),
                        x0 + 10, y0 + panelH - 14, COL_ACCENT, false);
            } else {
                graphics.drawString(font, "M 开/关（可在 选项→控制 改键） · ESC 关闭 · 播放时原版音乐静音",
                        x0 + 10, y0 + panelH - 14, COL_TEXT_DIM, false);
            }
        }

        private String statusText() {
            if (Library.isScanning()) {
                return "扫描中…";
            }
            if (Engine.isLoading()) {
                return "载入中…";
            }
            String error = Library.lastError();
            return error != null ? "扫描失败: " + error : Engine.status();
        }

        private void renderList(GuiGraphics graphics) {
            graphics.fill(listX, listY, listX + listW, listY + listH, COL_LIST);
            List<Track> tracks = view();
            int visible = listH / ROW_H;
            int maxScroll = Math.max(0, tracks.size() - visible);
            scroll = Math.max(0, Math.min(scroll, maxScroll));

            if (tracks.isEmpty()) {
                // 区分「一首歌都没有」和「搜索没命中」：两种情况该做的事完全不同
                if (!Library.tracks().isEmpty()) {
                    graphics.drawString(font, "没有找到包含「" + searchBox.getValue().trim() + "」的歌曲",
                            listX + 6, listY + 8, COL_TEXT_DIM, false);
                    graphics.drawString(font, "换个关键词试试，或清空搜索框看全部 " + Library.tracks().size() + " 首",
                            listX + 6, listY + 22, COL_TEXT_DIM, false);
                    return;
                }
                graphics.drawString(font, "还没有音乐。点右下「打开文件夹」，把音频文件",
                        listX + 6, listY + 8, COL_TEXT_DIM, false);
                graphics.drawString(font, "拖进去，再点「刷新列表」。目录：",
                        listX + 6, listY + 22, COL_TEXT_DIM, false);
                // 显示绝对路径：PCL 默认版本隔离时歌曲目录在 versions/<版本>/musicplayer/songs，
                // 只说「游戏目录」用户根本找不着
                graphics.drawString(font, fit(Library.songsDir().toString(), listW - 12),
                        listX + 6, listY + 38, COL_ACCENT, false);
                graphics.drawString(font, "支持 .ogg / .wav / .mp3（可放子文件夹）",
                        listX + 6, listY + 56, COL_TEXT_DIM, false);
                return;
            }

            Track playing = Engine.track();
            graphics.enableScissor(listX, listY, listX + listW, listY + listH);
            for (int i = 0; i < visible; i++) {
                int trackIndex = scroll + i;
                if (trackIndex >= tracks.size()) {
                    break;
                }
                Track track = tracks.get(trackIndex);
                int rowY = listY + i * ROW_H;
                // 高亮用当前 Track 本身比下标可靠：搜索过滤后列表下标已经和全量歌单对不上了
                boolean current = track == playing;

                if (current) {
                    graphics.fill(listX, rowY, listX + listW, rowY + ROW_H - 1, COL_ROW_SELECTED);
                    graphics.fill(listX, rowY, listX + 2, rowY + ROW_H - 1, COL_ACCENT);
                } else if (i % 2 == 0) {
                    graphics.fill(listX, rowY, listX + listW, rowY + ROW_H - 1, COL_ROW_ALT);
                }

                String title = fit(track.title(), listW - 56);
                graphics.drawString(font, title, listX + 6, rowY + 2, current ? COL_TEXT : COL_TEXT_DIM, false);

                String duration = track.durationText();
                graphics.drawString(font, duration, listX + listW - 6 - font.width(duration),
                        rowY + 2, COL_TEXT_DIM, false);
            }
            graphics.disableScissor();

            // 底部计数：搜索时显示「匹配 n 首」，否则显示当前滚动位置
            String counter;
            if (!searchBox.getValue().trim().isEmpty()) {
                counter = "匹配 " + tracks.size() + " 首 / 共 " + Library.tracks().size() + " 首";
            } else if (tracks.size() > visible) {
                counter = (scroll + 1) + "-" + Math.min(tracks.size(), scroll + visible) + " / " + tracks.size();
            } else {
                counter = "";
            }
            if (!counter.isEmpty()) {
                graphics.drawString(font, counter, listX + 6, listY + listH + 2, COL_TEXT_DIM, false);
            }
        }

        /** 超长文本按像素宽度截断并补省略号。 */
        private String fit(String text, int maxWidth) {
            if (font.width(text) <= maxWidth) {
                return text;
            }
            return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width("…"))) + "…";
        }

        private void renderProgress(GuiGraphics graphics) {
            graphics.fill(barX, barY, barX + barW, barY + barH, COL_BAR_BG);
            int filled = (int) (barW * Engine.progress());
            if (filled > 0) {
                graphics.fill(barX, barY, barX + filled, barY + barH, COL_BAR);
            }
            int knobX = barX + filled;
            graphics.fill(knobX - 1, barY - 2, knobX + 1, barY + barH + 2, COL_ACCENT);

            graphics.drawString(font, Engine.positionText() + " / " + Engine.durationText(),
                    barX, barY + 9, COL_TEXT_DIM, false);

            String volume = "音量 " + Math.round(Engine.volume() * 100) + "%";
            graphics.drawString(font, volume, x0 + PANEL_W - 10 - font.width(volume),
                    barY + 9, COL_TEXT_DIM, false);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            if (button == 0 && mouseX >= listX && mouseX < listX + listW
                    && mouseY >= listY && mouseY < listY + listH) {
                int row = scroll + (int) ((mouseY - listY) / ROW_H);
                List<Track> shown = view();
                if (row >= 0 && row < shown.size()) {
                    // 过滤后的行号要换算回全量歌单的真实下标，否则播放的会是别的歌
                    int real = indexOf(Library.tracks(), shown.get(row));
                    if (real >= 0) {
                        Engine.setPlaylist(Library.tracks());
                        Engine.playIndex(real);
                    }
                }
                // 点列表就收走搜索框焦点，免得之后按 M 被当成打字
                searchBox.setFocused(false);
                return true;
            }
            if (button == 0 && mouseX >= barX && mouseX <= barX + barW
                    && mouseY >= barY - 4 && mouseY <= barY + barH + 4) {
                Engine.seek((mouseX - barX) / (double) barW);
                return true;
            }
            return super.mouseClicked(mouseX, mouseY, button);
        }

        @Override
        public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
            int visible = listH / ROW_H;
            int maxScroll = Math.max(0, view().size() - visible);
            scroll = Math.max(0, Math.min(maxScroll, scroll - (int) Math.signum(delta)));
            return true;
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        /**
         * 打开歌单文件夹，三层兜底。
         * <p>
         * 原先用 JFileChooser 有个致命问题：parent 传 null 时对话框没有 owner，
         * 在 Windows 上会弹到 MC 窗口背后，玩家只看到「点了没反应」。
         * 而 Desktop.open 失败时又只往聊天栏写提示 —— 播放器界面正开着，聊天栏被面板挡着。
         * 所以这里改成：直接起 explorer 进程（不经过 AWT），失败才降级，提示一律画在界面内。
         */
        private void openFolder() {
            Path dir = Library.songsDir();
            String path = dir.toAbsolutePath().toString();

            // ① Windows 资源管理器：起独立进程，最可靠，不受 AWT 状态影响
            try {
                new ProcessBuilder("explorer.exe", path).start();
                setHint("已打开歌单文件夹，把音频拖进去，再点「刷新列表」");
                return;
            } catch (Throwable t) {
                LOGGER.debug("[MusicPlayer] explorer 打开失败，改用 Desktop", t);
            }

            // ② AWT Desktop（走 ShellExecute，非 Windows 平台靠这条）
            try {
                java.awt.Desktop.getDesktop().open(dir.toFile());
                setHint("已打开歌单文件夹，把音频拖进去，再点「刷新列表」");
                return;
            } catch (Throwable t) {
                LOGGER.debug("[MusicPlayer] Desktop 打开失败", t);
            }

            // ③ 都不行就把路径塞进剪贴板，玩家可以粘到资源管理器地址栏
            copyToClipboard(path);
            setHint("无法自动打开，路径已复制到剪贴板");
        }

        /** 用 GLFW 写系统剪贴板：不依赖 AWT，不会触发 headless 异常。 */
        private void copyToClipboard(String text) {
            try {
                GLFW.glfwSetClipboardString(Minecraft.getInstance().getWindow().getWindow(), text);
            } catch (Throwable t) {
                LOGGER.warn("[MusicPlayer] 写剪贴板失败", t);
            }
        }

        private void setHint(String text) {
            hint = text;
            hintAt = System.currentTimeMillis();
        }

        private static class VolumeSlider extends AbstractSliderButton {

            VolumeSlider(int x, int y, int width, int height, double value) {
                super(x, y, width, height, Component.empty(), value);
                updateMessage();
            }

            @Override
            protected void updateMessage() {
                setMessage(Component.literal("音量 " + Math.round(value * 100) + "%"));
            }

            @Override
            protected void applyValue() {
                Engine.setVolume((float) value);
            }
        }
    }
}
