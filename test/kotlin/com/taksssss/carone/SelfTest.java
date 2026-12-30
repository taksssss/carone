package com.taksssss.carone;

import androidx.media3.common.C;
import androidx.media3.exoplayer.LoadControl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * PC 端自测：只编译不依赖 Android 的类，验证从主工程抽出来这一份逻辑<b>没有抽坏</b>。
 *
 * <p>跑法：{@code bash build-test.sh}
 */
public final class SelfTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        System.out.println("== CarOne · 纯逻辑自测 ==");

        System.out.println("[1] 帧封装（8B / 12B 两种头）");
        testFrameEightByte();
        testFrameTwelveByte();
        testFrameToBytes();
        testFrameRejectOversize();

        System.out.println("[2] 通道常量");
        testChannels();

        System.out.println("[3] 握手报文");
        testHello();
        testPbDump();
        testMdInfoAck();
        testStatisticsInfo();
        testCapability();
        testVideoFormat();
        testParseVideoFormat();
        testEncodeSize();

        System.out.println("[3b] 音频路径提示");
        testAudioRouteHint();

        System.out.println("[4] 视频 ACK 压/放（新逻辑）");
        testVideoAckHold();

        System.out.println("[5] H.264 拼帧");
        testAvcStreamFrameSplit();
        testAvcStreamChunkIndependent();
        testAvcStreamNormalize();
        testHevcKeyframeDetect();
        testSpsParse();

        System.out.println("[6] 触摸");
        testTouchMap();
        testCarlifeTouch();

        System.out.println("[7] 密钥");
        testAesKey();

        System.out.println("[8] 解码器选择（media3 策略）");
        testCodecScore();

        System.out.println("[9] 音频参数（MEDIA 0x30001）");
        testAudioConfig();

        System.out.println("[10] LoadControl 覆盖完整性（接口 default 会抛异常）");
        testLoadControlCoverage();

        System.out.println("[11] PTS 时间轴（停顿要抹平，否则永久晚一截）");
        testPtsFirstFrame();
        testPtsSteady();
        testPtsStallCut();
        testPtsMonotonic();

        System.out.println("[12] 速度追赶（改 PTS 会被当过期帧丢掉，只能改播放速度）");
        testSpeedIdle();
        testSpeedCatchUp();
        testSpeedHysteresis();
        testSpeedCaps();
        testSpeedSettles();

        System.out.println("[13] PCM 体检（有数据没声音时，先分清静音 / 正常 / 密文）");
        testPcmSilence();
        testPcmSine();
        testPcmCipher();
        testPcmOddLength();
        testPcmNoiseLike();
        testPcmAccumulator();

        System.out.println("[14] 关键帧闸门（换解码器之后只放行 IDR，别的字节不许进硬解）");
        testStartsWithIdr();
        testNalTypes();
        testAwaitKeyGate();
        testKeyCacheHygiene();

        System.out.println("[15] 叫醒解码器的关键帧必须自带 SPS/PPS（日志里唯一的成败差别）");
        testPrependParams();

        System.out.println("[16] 每一张 IDR 都得自带参数集（两条通路共用的上游，只补一次）");
        testEveryIdrCarriesParams();

        System.out.println("[17] 首帧看门狗的门禁（流还没开始就不许换引擎 —— 「还没连就切 M3」）");
        testWatchGate();

        System.out.println("[18] 帧读到一半停住 = 解析错位（「TTS 字节在涨、导航没声音」里唯一的证据）");
        testFrameStall();

        System.out.println("[19] TTS 载荷取证（定长/变长、有没有帧头 —— 别再靠听感猜格式）");
        testTtsStat();

        System.out.println("[20] 播报重采样（16k 单声道 → 48k 双声道，两条轨同采样率）");
        testResDisplay();
        testRtcRelink();
        testStun();
        testStunCandidate();
        testIceFallback();
        testTeslaVpnGate();
        testCastGate();
        testCapturePolicyGate();
        testAudioUsageGate();
        testAudioRouteGate();
        testAudioOutFormat();
        testResample();

        System.out.println("[21] 播报混进主轨（只留一条 AudioTrack —— 系统再没有第二条流可折腾）");
        testNavMix();
        testResampleStream();
        testNavMix44100();
        testNavPrefill();

        System.out.println("[22] 混音不许破音（软限幅 / 静音不压音乐 / 结束平滑回满 / 帧对齐）");
        testNavNoBreak();

        System.out.println("[23] 播报期间音乐不许抖（静音块也要保持让路 —— 「断断续续」）");
        testNavHold();

        System.out.println("[24] 日志打包（导出的 zip 解不开 = 现场全丢，比没有日志更糟）");
        testLogPack();

        System.out.println("[25] 98311 只发前三个字段（第 9 位默认关：打开它会让触控整块失效）");
        testEncoderInit();

        System.out.println("[26] 0x10026 模块表解析（只读不发，结构必须解对）");
        testModuleControl();

        System.out.println("[27] 对端自有档位：记住它 → 报它 → 重新试探时回默认缩放档");
        testPeerProfile();

        System.out.println("[28] 帧率提示：检测到不足 60 帧才弹，60 帧/没报都不弹");
        testFpsHint();

        System.out.println("[29] 手动连接连谁：另一台设备优先，一台都没有就连本机自己");
        testPeerPick();

        System.out.println("[30] 浏览器地址：类型按 framework/接口名判，Wi-Fi 排在热点前面");
        testLanAddresses();

        System.out.println("[31] 浏览器二进制帧：参数集/视频帧的字节布局");
        testWebFrames();

        System.out.println("[32] B 图识别：slice_type 与 nal_ref_idc");
        testBSlices();

        System.out.println("[33] 连接档位：新增小米/vivo 不挪老值，按厂商识别且只认这三家");
        testVendorDetect();
        System.out.println("[25] 兼容仪表封包");
        testClusterProfiles();
        testDropdownLayout();
        testBrowserMediaKey();
        testCarlifeMediaInfo();
        testClusterRtp();
        testClusterHeartbeat();
        testClusterPxc();

        System.out.println("[34] 可信 HTTPS：域名校验 / 配置解析 / DER 编解码 / 调度规则");
        testPublicName();

        System.out.println("== 结果：" + pass + " 通过 / " + fail + " 失败 ==");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------ 帧

    private static void testFrameEightByte() {
        byte[] body = {0x08, 0x04, 0x10, 0x00};
        CarlifeFrame f = CarlifeFrame.of(CarlifeChannel.CMD, 0x18001, body);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            f.write(out, 0);
        } catch (IOException e) {
            check("8B 头写入不抛异常", false);
            return;
        }
        byte[] raw = out.toByteArray();
        check("8B 头总长 = 8 + body", raw.length == 8 + body.length);
        check("8B 头长度字段是大端 u16", CarlifeFrame.u16(raw, 0) == body.length);
        check("8B 头消息号是 u32（0x18001 不能读成 u16）",
                CarlifeFrame.u32(raw, 4) == 0x18001L);

        try {
            CarlifeFrame back = CarlifeFrame.read(new ByteArrayInputStream(raw), CarlifeChannel.CMD);
            check("8B 头读回消息号", back != null && back.messageId == 0x18001);
            check("8B 头读回 body", back != null && hex(back.body).equals(hex(body)));
        } catch (IOException e) {
            check("8B 头读回不抛异常（" + e + "）", false);
        }
    }

    private static void testFrameTwelveByte() {
        byte[] body = new byte[64];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }
        CarlifeFrame f = new CarlifeFrame(CarlifeChannel.VIDEO, 0x20001, 1792480110L, 0, body);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            f.write(out, 0);
        } catch (IOException e) {
            check("12B 头写入不抛异常", false);
            return;
        }
        byte[] raw = out.toByteArray();
        check("12B 头总长 = 12 + body", raw.length == 12 + body.length);
        check("12B 头带时间戳", CarlifeFrame.u32(raw, 4) == 1792480110L);

        try {
            CarlifeFrame back = CarlifeFrame.read(new ByteArrayInputStream(raw), CarlifeChannel.VIDEO);
            check("12B 头读回消息号", back != null && back.messageId == 0x20001);
            check("12B 头读回时间戳", back != null && back.timestamp == 1792480110L);
            check("12B 头读回 body", back != null && back.body.length == body.length);
        } catch (IOException e) {
            check("12B 头读回不抛异常（" + e + "）", false);
        }
    }

    private static void testFrameToBytes() {
        // 改造后「编码」和「写 socket」分开了：主线程只能拿 toBytes()，写由发送线程做。
        // 所以这里必须钉住「toBytes 和原来的 write 产出完全一致」，否则线上的帧格式就变了。
        byte[] body = {0x01, 0x02, 0x03, 0x04, 0x05};
        for (CarlifeChannel ch : new CarlifeChannel[]{
                CarlifeChannel.CMD, CarlifeChannel.TOUCH, CarlifeChannel.VIDEO}) {
            CarlifeFrame f = CarlifeFrame.of(ch, 0x1234, body);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] direct;
            try {
                f.write(out, 0);
                direct = f.toBytes(0);
            } catch (IOException e) {
                check("toBytes 不抛异常（" + ch + "）", false);
                continue;
            }
            check("toBytes 与原 write 逐字节一致（" + ch + "）",
                    hex(out.toByteArray()).equals(hex(direct)));
            check("toBytes 长度 = 头 + body（" + ch + "）",
                    direct.length == ch.headerSize + body.length);
        }
        boolean threw = false;
        try {
            // 8 字节头的长度字段是 u16，塞不下 0x10000
            CarlifeFrame.of(CarlifeChannel.CMD, 1, new byte[0x10000]).toBytes(0);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("body 超过 u16 时 toBytes 抛 IllegalArgumentException", threw);
    }

    private static void testCodecScore() {
        int hwC2Vendor = CodecPicker.score(true, false, "c2.qti.avc.decoder");
        int hwOmxVendor = CodecPicker.score(true, false, "OMX.qcom.video.decoder.avc");
        int swGoogle = CodecPicker.score(false, true, "OMX.google.h264.decoder");
        check("硬件 Codec2 厂商解码器分数最高 " + hwC2Vendor,
                hwC2Vendor > hwOmxVendor && hwOmxVendor > swGoogle);
        check("软件解码器分数为负 " + swGoogle, swGoogle < 0);
        check("c2. 前缀识别为 Codec2", CodecPicker.isCodec2("c2.qti.avc.decoder"));
        check("OMX. 前缀不是 Codec2", !CodecPicker.isCodec2("OMX.qcom.video.decoder.avc"));
        check("qti 是厂商解码器", CodecPicker.isVendor("c2.qti.avc.decoder"));
        check("google 不是厂商解码器", !CodecPicker.isVendor("OMX.google.h264.decoder"));
        check("isCodec2(null) 不抛异常", !CodecPicker.isCodec2(null));
    }

    private static void testAudioConfig() {
        // 19:26 实机抓到的 0x30001，AES 解出来的原文：08 c4 d8 02 10 02 18 10
        int[] a = CarlifeAudio.parseConfig(new byte[]{
                0x08, (byte) 0xc4, (byte) 0xd8, 0x02, 0x10, 0x02, 0x18, 0x10});
        check("音频参数 44100/2/16 → " + str(a),
                a != null && a[0] == 44100 && a[1] == 2 && a[2] == 16);
        check("空 body 返回 null", CarlifeAudio.parseConfig(new byte[0]) == null);
        // 未知的 length-delimited 字段必须整段跳过，不能把后面的 1 号字段读成别的
        int[] b = CarlifeAudio.parseConfig(new byte[]{
                0x2a, 0x03, 1, 2, 3, 0x08, (byte) 0x80, 0x7d});
        check("跳过未知字段后仍能读出 16000 → " + str(b), b != null && b[0] == 16000);
        check("human(176400) → " + CarlifeAudio.human(176400), "172KB".equals(CarlifeAudio.human(176400)));
    }

    private static void testFrameRejectOversize() {
        // CMD 的 maxBody 是 0x7fff，这里直接造一个 0x8000 的长度头
        byte[] raw = new byte[8];
        CarlifeFrame.putU16(raw, 0, 0x8000);
        CarlifeFrame.putU32(raw, 4, 0x18001);
        boolean threw = false;
        try {
            CarlifeFrame.read(new ByteArrayInputStream(raw), CarlifeChannel.CMD);
        } catch (IOException e) {
            threw = true;
        }
        check("长度越界一律拒绝（避免被异常流吃光内存）", threw);
    }

    // ------------------------------------------------------------ 通道

    private static void testChannels() {
        check("CMD  = 7240 / 8B 头",
                CarlifeChannel.CMD.port == 7240 && CarlifeChannel.CMD.headerSize == 8);
        check("VIDEO= 8240 / 12B 头",
                CarlifeChannel.VIDEO.port == 8240 && CarlifeChannel.VIDEO.headerSize == 12);
        check("TOUCH= 9340 / 8B 头",
                CarlifeChannel.TOUCH.port == 9340 && CarlifeChannel.TOUCH.headerSize == 8);
        check("七条通道齐全", CarlifeChannel.values().length == 7);
        check("按端口能反查", CarlifeChannel.ofPort(9440) == CarlifeChannel.DATA);
        check("未知端口返回 null", CarlifeChannel.ofPort(1234) == null);
    }

    // ------------------------------------------------------------ 报文

    private static void testHello() {
        check("0x18001 = 08 04 10 00（4B）",
                hex(Pb.hello()).equals("08041000"));
    }

    /**
     * 排障用的 protobuf 转储（[28] 之后加的）：把一段未知消息摊成字段。
     *
     * 它不参与协议，但它是「车机版本未经授权」这类问题的唯一观察手段 ——
     * 解错了会把我们往错误方向带，所以形式要钉死。
     */
    private static void testPbDump() {
        check("0x18001 摊开 = {1:4 2:0}",
                Pb.dump(Pb.hello()).equals("{1:4 2:0}"));
        check("空消息（含 null）→ (empty)",
                Pb.dump(new byte[0]).equals("(empty)") && Pb.dump(null).equals("(empty)"));
        String dumped03 = Pb.dump(Pb.receiverInfo("CarOne", "a", "b", "1.0"));
        check("字符串字段带引号：0x18003 摊开含 \"CarOne\"",
                dumped03.contains("\"CarOne\""));
        check("字段号 ≥ 16（tag 两字节）也要摆对：20 号是版本串",
                dumped03.endsWith("20:\"1.0\"}"));
        check("不是合法 protobuf → 退回 raw，不抛异常",
                Pb.dump(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF}).startsWith("raw "));
        check("嵌套字段摊成内层 {}，且长度对不上时打字节数",
                Pb.dump(Pb.mdInfoAck(Pb.newMdVersion())).startsWith("{1:\""));

        // 0x18003 按真实 proto（CarlifeDeviceInfo）的字段语义：1 os / 4 brand /
        // 14 model / 20 sdk / 21 sdk_int / 24 carlifeversion。field 24 是手机端
        // 判「车机版本」的那一位，曾经整位缺失 —— 缺了就回 0x1004b {1:0}。
        String dev = Pb.dump(Pb.deviceInfo("Android", "Baidu", "CarOne", "37", 37, "4.1.9.3"));
        check("deviceInfo 带 carlifeversion（field 24）",
                dev.contains("24:\"4.1.9.3\""));
        check("deviceInfo 带 sdk_int（field 21）",
                dev.contains("21:37"));
        check("deviceInfo 的 20 号是 API 级字符串，不是版本号",
                dev.contains("20:\"37\""));
        check("deviceInfo 四个字段各就各位（21/24 都是两字节 tag）",
                dev.startsWith("{1:\"Android\" 4:\"Baidu\" 14:\"CarOne\""));
    }

    private static void testMdInfoAck() {
        String v = Pb.newMdVersion();
        check("Car+ 的 nonce 形如 2.0;<32hex>（" + v + "）",
                v.matches("2\\.0;[0-9a-f]{32}"));
        check("Car+ 的 0x18048 整包必须是 38B",
                Pb.mdInfoAck(v).length == 38);

        // 真 CarLife 要的是「连接时间」，不是随机串：手机端从里面解出时间拼成
        // brand + model + sdk + 时间当成授权信息。
        String a = Pb.newAuthRandom(0L);
        check("对端模式的 randomValue 是 2.0;<yyyy-MM-dd-HH-mm-ss>（" + a + "）",
                a.matches("2\\.0;\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}"));
        check("对端模式的 randomValue 长度 23（" + a.length() + "）", a.length() == 23);
        check("对端模式的 0x18048 整包是 25B", Pb.mdInfoAck(a).length == 25);
        check("两种 randomValue 不能混用（hex 版解析不出时间）",
                !Pb.newAuthRandom(0L).matches("2\\.0;[0-9a-f]{32}"));
    }

    private static void testStatisticsInfo() {
        // 0x18027 是 CarlifeStatisticsInfo：1 cuid / 2 versionName / 3 versionCode /
        // 4 channel。手机端把 field 4 当车机渠道号送去 checkChannel，格式不对就参与不了授权。
        String dumped = Pb.dump(Pb.channelInfo("carone-receiver", "0.3.0", 1, "20011100"));
        check("0x18027 摊开后 1/2/3/4 各就各位（" + dumped + "）",
                dumped.startsWith("{1:\"carone-receiver\" 2:\"0.3.0\" 3:1 4:\"20011100\""));
        check("渠道号必须是 8 位、以 2 开头", "20011100".matches("2\\d{7}"));
        check("渠道号不能是售后渠道 20000000",
                !"20011100".equals("20000000") && "20000000".matches("2\\d{7}"));
    }

    private static void testCapability() {
        check("0x18052 CONTENT_ENCRYPTION=1（单条）→ 26B", Pb.capability(1).length == 26);
        check("0x18052 首字段是条目数 1",
                (Pb.capability(1)[0] & 0xff) == 0x08 && (Pb.capability(1)[1] & 0xff) == 1);

        // 握手用的特征配置必须包含 DISABLE_RESOLUTION_OPTION（否则引擎把宽压回 1920）
        byte[] feat = Pb.featureConfig(1);
        String s = new String(feat, java.nio.charset.StandardCharsets.ISO_8859_1);
        check("特征配置含 DISABLE_RESOLUTION_OPTION", s.contains("DISABLE_RESOLUTION_OPTION"));
        check("特征配置含 CONTENT_ENCRYPTION", s.contains("CONTENT_ENCRYPTION"));
        check("特征配置首字段是条目数 2",
                (feat[0] & 0xff) == 0x08 && (feat[1] & 0xff) == 2);
        check("特征配置比单条版本长（" + feat.length + "B > 26B）", feat.length > 26);
    }

    private static void testVideoFormat() {
        // 08 <w> 10 <h> 18 <fps>；1920 / 1080 各占两字节 varint，所以整包 8B
        byte[] b = Pb.videoFormat(1920, 1080, 30);
        check("0x18007 视频格式 8B（w/h 各两字节 varint）", b.length == 8);
        check("宽 1920 → 80 0f", hex(b, 1, 2).equals("800f"));
        check("高 1080 → b8 08", hex(b, 4, 2).equals("b808"));
        check("帧率 30 → 1e", (b[7] & 0xff) == 30);
    }

    /**
     * 0x18007 的编码分辨率：**屏幕原生尺寸，方向由调用方决定，对齐到偶数**。
     *
     * 走过的弯路（都别再走回去）：吸附到 1920 两档 → 原样透传但漏掉对齐 → 原生 + 16 对齐
     * → 「宽超 1920 就整档回落」改成 1920 内等比。
     *
     * 「1920 是上限」这个前提是错的：真正的闸门是 0x18052 里的
     * `DISABLE_RESOLUTION_OPTION`。参考实现 CarPToCarL 打开它之后，98311 报 2760×1256
     * （两个数都不是 16 的倍数）被原样采纳 —— 顺带证明 16 对齐从来不是协议要求。
     *
     * 对齐粒度取 **2**：8 对齐会白丢最多 6 个像素，而唯一有规范依据的下限是
     * YUV 4:2:0 的色度偶数对齐。「8 才不缺列」只是推断，没有独立证据。
     *
     * 断言盯：横竖都不被翻转、对齐到偶数、一个像素都不白丢、比例误差 <1%、兜底值不变。
     */
    /** 重编码偏好：默认低延迟，两档参数必须真的拉开差距，非法值回到默认。 */
    /** 音频通道提示：入口是投屏画面的车联设置（V304），四家具体路径原样保留。 */
    private static void testAudioRouteHint() {
        check("OPPO 路径含小布助手", AudioRouteHint.path(VendorDetect.MODE_OPLUS).contains("小布助手"));
        check("OPPO 路径含互联通道传输音频",
                AudioRouteHint.path(VendorDetect.MODE_OPLUS).contains("互联通道传输音频"));
        check("vivo 路径含 Jovi 与蓝牙", AudioRouteHint.path(VendorDetect.MODE_VIVO).contains("Jovi")
                && AudioRouteHint.path(VendorDetect.MODE_VIVO).contains("蓝牙"));
        check("荣耀路径是音频播放通道",
                AudioRouteHint.path(VendorDetect.MODE_HONOR).contains("音频播放通道"));
        check("小米路径含音频输出",
                AudioRouteHint.path(VendorDetect.MODE_XIAOMI).contains("音频输出"));
        check("四家路径互不相同",
                !AudioRouteHint.path(VendorDetect.MODE_OPLUS).equals(AudioRouteHint.path(VendorDetect.MODE_VIVO))
                        && !AudioRouteHint.path(VendorDetect.MODE_VIVO).equals(AudioRouteHint.path(VendorDetect.MODE_HONOR))
                        && !AudioRouteHint.path(VendorDetect.MODE_HONOR).equals(AudioRouteHint.path(VendorDetect.MODE_XIAOMI)));
        check("未知档位给蓝牙媒体音频兜底",
                AudioRouteHint.path(99).contains("媒体音频"));
        check("标题短（不超过 8 字）", AudioRouteHint.TITLE.length() <= 8);
        check("四家正文用同一套引导句",
                AudioRouteHint.body(VendorDetect.MODE_OPLUS).contains(AudioRouteHint.ACTION)
                        && AudioRouteHint.body(VendorDetect.MODE_VIVO).contains(AudioRouteHint.ACTION)
                        && AudioRouteHint.body(VendorDetect.MODE_HONOR).contains(AudioRouteHint.ACTION)
                        && AudioRouteHint.body(VendorDetect.MODE_XIAOMI).contains(AudioRouteHint.ACTION));
        check("OPPO 关闭写在路径步骤里",
                AudioRouteHint.path(VendorDetect.MODE_OPLUS).contains("关闭")
                        && AudioRouteHint.path(VendorDetect.MODE_OPLUS).contains("互联通道传输音频"));
        // V304 核心：入口措辞「投屏画面的车联设置」，不再说「手机设置」；路径仍保留
        check("入口说投屏画面的车联设置",
                AudioRouteHint.body(VendorDetect.MODE_OPLUS).contains("投屏画面的车联设置"));
        check("不再误导去手机设置", !AudioRouteHint.body(VendorDetect.MODE_OPLUS).contains("手机设置"));
        check("正文仍带四家设置路径（路径原样保留）",
                AudioRouteHint.body(VendorDetect.MODE_OPLUS).contains(AudioRouteHint.path(VendorDetect.MODE_OPLUS))
                        && AudioRouteHint.body(VendorDetect.MODE_VIVO).contains(AudioRouteHint.path(VendorDetect.MODE_VIVO)));
        check("正文以路径结尾（供界面层加粗）",
                AudioRouteHint.body(VendorDetect.MODE_HONOR).endsWith(AudioRouteHint.path(VendorDetect.MODE_HONOR)));
        check("正文含车机蓝牙引导", AudioRouteHint.body(VendorDetect.MODE_XIAOMI).contains("车机蓝牙"));
    }

    /**
     * 首页分辨率显示来源：**没连着时绝不用上一轮的残留值**（切档显示不变的根因）。
     */
    private static void testStun() {
        byte[] req = new byte[]{
                0x00, 0x01, 0x00, 0x00,
                0x21, (byte) 0x12, (byte) 0xa4, 0x42,
                0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88,
                (byte) 0x99, (byte) 0xaa, (byte) 0xbb, (byte) 0xcc
        };
        check("合法 binding request 被识别", Stun.isBindingRequest(req));
        check("magic cookie 校验", Stun.magicAt(req));
        check("空/短报文不是 binding request",
                !Stun.isBindingRequest(null) && !Stun.isBindingRequest(new byte[8]));
        byte[] bad = req.clone();
        bad[4] = 0x00;
        check("magic cookie 错的不认", !Stun.isBindingRequest(bad));
        byte[] notReq = req.clone();
        notReq[1] = 0x02;
        check("非 binding type 不认", !Stun.isBindingRequest(notReq));

        // IPv4 无符号转换：192.168.93.142 -> 0xc0a85d8e
        byte[] ipBytes = new byte[]{(byte) 192, (byte) 168, 93, (byte) 142};
        check("IPv4 转无符号 Int", Stun.ipv4ToInt(ipBytes) == 0xc0a85d8e);

        // XOR-MAPPED-ADDRESS：端口与 magic 高 16 位异或，地址与整个 magic 异或
        byte[] xma = Stun.xorMappedValue(0xc0a85d8e, 50691);
        check("XOR-MAPPED value 长度 8", xma.length == 8);
        check("family=IPv4", xma[0] == 0 && xma[1] == 1);
        int xport = ((xma[2] & 0xff) << 8) | (xma[3] & 0xff);
        check("端口被 XOR", xport == (50691 ^ (Stun.MAGIC >>> 16)));
        int xaddr = Stun.ipv4ToInt(new byte[]{xma[4], xma[5], xma[6], xma[7]});
        check("地址被 XOR", xaddr == (0xc0a85d8e ^ Stun.MAGIC));

        byte[] resp = Stun.bindingResponse(req, 0xc0a85d8e, 50691);
        check("响应非空且长度 32", resp != null && resp.length == 32);
        check("响应 type=success", resp[0] == 0x01 && resp[1] == 0x01);
        check("响应回显 transaction-id", resp[8] == 0x11 && resp[19] == (byte) 0xcc);
        check("响应带 XOR-MAPPED 属性", resp[20] == 0x00 && resp[21] == 0x20);
        check("非法请求不响应", Stun.bindingResponse(null, 0, 0) == null);
    }

    /** Tesla 跨网段 ICE 回退：srflx 不同段时用 6.6.6.6 共同地址汇合（V314）。 */
    private static void testIceFallback() {
        check("同一 /24 算可达", IceFallback.sameSubnet("10.163.145.63", "10.163.145.140"));
        check("不同 /24 不算可达", !IceFallback.sameSubnet("10.76.161.178", "10.103.35.209"));
        check("不同网段不算可达", !IceFallback.sameSubnet("10.76.161.178", "192.168.229.229"));
        check("非法 IP 不算可达", !IceFallback.sameSubnet("bad", "10.163.145.140"));
        check("null 不算可达", !IceFallback.sameSubnet(null, "10.163.145.140"));
        java.util.List<String> phones = java.util.Arrays.asList(
                "10.103.35.209", "172.20.10.3", "192.168.229.229", "6.6.6.6");
        check("srflx 命中手机某候选 -> STUN 打洞可用",
                IceFallback.srflxReachable("10.163.145.63",
                        java.util.Arrays.asList("10.163.145.140", "6.6.6.6")));
        check("srflx 全不命中 -> 需要回退",
                !IceFallback.srflxReachable("10.76.161.178", phones));
        check("Tesla + srflx 不同段 -> 启用桥接",
                IceFallback.shouldUseBridge(true, "10.76.161.178", phones));
        check("Tesla + srflx 同段 -> 不启用桥接",
                !IceFallback.shouldUseBridge(true, "10.163.145.63",
                        java.util.Arrays.asList("10.163.145.140")));
        check("非 Tesla 不启用桥接",
                !IceFallback.shouldUseBridge(false, "10.76.161.178", phones));
        check("没有 srflx 不启用桥接", !IceFallback.shouldUseBridge(true, null, phones));
        String native6 = "a=candidate:4 1 UDP 2114977023 6.6.6.6 59675 typ host";
        String boosted = IceFallback.boostPriority(native6);
        check("6.6.6.6 候选优先级被提到最高",
                boosted != null && boosted.contains(String.valueOf(IceFallback.BRIDGE_PRIORITY)));
        String physical = "a=candidate:1 1 UDP 2114977791 10.103.35.209 59675 typ host";
        check("非桥接候选不改优先级", physical.equals(IceFallback.boostPriority(physical)));
        check("高 RTT 用大窗口", IceFallback.imageWindow(true) == IceFallback.IMAGE_WINDOW_FAST);
        check("默认用小窗口", IceFallback.imageWindow(false) == IceFallback.IMAGE_WINDOW_DEFAULT);
    }

    private static void testStunCandidate() {
        // srflx 候选行：Tesla 真车日志里 STUN 看到的车机映射地址 10.163.145.63:45013
        String line = StunCandidate.srflxLine("10.163.145.63", 45013);
        check("srflx 候选行格式", line != null
                && line.equals("candidate:1 1 udp 2130706431 10.163.145.63 45013 typ srflx"));
        check("srflx 候选地址提取", "10.163.145.63:45013".equals(StunCandidate.candidateAddress(line)));
        check("空 IP 不生成候选", StunCandidate.srflxLine(null, 45013) == null);
        check("非法 IP 不生成候选", StunCandidate.srflxLine("999.1.1.1", 45013) == null);
        check("IP 前导零不生成候选", StunCandidate.srflxLine("010.1.1.1", 45013) == null);
        check("端口 0 不生成候选", StunCandidate.srflxLine("10.163.145.63", 0) == null);
        check("端口越界不生成候选", StunCandidate.srflxLine("10.163.145.63", 65536) == null);
        check("空候选行地址提取为 null", StunCandidate.candidateAddress(null) == null);

        String sdp = "v=0\r\n"
                + "o=- 0 0 IN IP4 127.0.0.1\r\n"
                + "s=-\r\n"
                + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
                + "a=candidate:0 1 udp 2130706431 10.163.145.140 45013 typ host\r\n"
                + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
                + "a=setup:passive\r\n"
                + "a=candidate:0 1 udp 2130706431 192.168.93.142 45013 typ host\r\n";

        // 注入：应插到 m=video 段的候选之后，保留 CRLF 和原有行
        String injected = StunCandidate.appendToAnswer(sdp, line);
        check("注入后 SDP 含 srflx 候选", injected.contains("a=" + line));
        check("注入保留 CRLF", injected.contains("\r\n"));
        int videoAt = injected.indexOf("m=video");
        int srflxAt = injected.indexOf("a=" + line);
        check("srflx 插在 m=video 之后", videoAt >= 0 && srflxAt > videoAt);
        int nextM = injected.indexOf("\nm=", videoAt + 1);
        check("srflx 未越过下个 m 段（此处无后续段）", nextM < 0 || srflxAt < nextM);

        // 幂等：同样 ip:port 已存在就不再追加
        String twice = StunCandidate.appendToAnswer(injected, line);
        check("重复注入幂等", twice.equals(injected));
        // 同端口不同 IP 算新候选（车机 host 192.168.93.142:45013 与 srflx 10.163.145.63:45013）
        check("同端口不同 IP 视为不同候选",
                !"192.168.93.142:45013".equals(StunCandidate.candidateAddress(line)));

        // 无 m=video 时追加到结尾；空 SDP 原样返回
        String noVideo = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n";
        String appended = StunCandidate.appendToAnswer(noVideo, line);
        check("无 video 段追加到结尾", appended.endsWith("a=" + line));
        check("空 SDP 原样返回", "".equals(StunCandidate.appendToAnswer("", line)));
        check("空候选行原样返回", sdp.equals(StunCandidate.appendToAnswer(sdp, null)));
    }

    private static void testTeslaVpnGate() {
        // 开关开 + 车联已连上才建（连上车联后检查；会话中打开开关也建）。
        check("全条件满足才建 VPN",
                TeslaVpnGate.wanted(true, true, true, true, false));
        // 车联没连上不建：只开 App / 只开开关 / 刚发起连接都太早。
        check("车联没连上不建（打开 App 不建 VPN）",
                !TeslaVpnGate.wanted(true, true, false, true, false));
        check("开关关着不建",
                !TeslaVpnGate.wanted(false, true, true, true, false));
        check("本地投屏不建",
                !TeslaVpnGate.wanted(true, false, true, true, false));
        check("没授权不建",
                !TeslaVpnGate.wanted(true, true, true, false, false));
        check("已跑着不重复建",
                !TeslaVpnGate.wanted(true, true, true, true, true));
        check("全关不建", !TeslaVpnGate.wanted(false, false, false, false, false));
        check("只开开关+本地投屏+已连上 仍不建",
                !TeslaVpnGate.wanted(true, false, true, true, false));
    }

    /** 录屏卡顿 V312：除 PEER 外跟随系统媒体输出，不硬钉扬声器（CarMode 路由策略）。 */
    private static void testAudioRouteGate() {
        // CarMode followPhysicalSystemOutput = unknownReplayUsage || HONOR || XIAOMI
        check("OPPO 档跟随系统", AudioRouteGate.followSystem(VendorDetect.MODE_OPLUS));
        check("vivo 档跟随系统", AudioRouteGate.followSystem(VendorDetect.MODE_VIVO));
        check("小米档跟随系统", AudioRouteGate.followSystem(VendorDetect.MODE_XIAOMI));
        check("荣耀档跟随系统", AudioRouteGate.followSystem(VendorDetect.MODE_HONOR));
        check("PEER 档不跟随（钉扬声器）",
                !AudioRouteGate.followSystem(VendorDetect.MODE_PEER));
        // 有系统输出就清 preference 跟随；没有才钉扬声器
        check("跟随档+系统有输出 -> 跟随系统",
                AudioRouteGate.shouldFollowSystem(true, true));
        check("跟随档+系统无输出 -> 不跟随",
                !AudioRouteGate.shouldFollowSystem(true, false));
        check("非跟随档不跟随系统",
                !AudioRouteGate.shouldFollowSystem(false, true));
        check("跟随档+系统无输出 -> 钉扬声器",
                AudioRouteGate.shouldPinSpeaker(true, false));
        check("跟随档+系统有输出 -> 不钉",
                !AudioRouteGate.shouldPinSpeaker(true, true));
        check("非跟随档 -> 钉扬声器",
                AudioRouteGate.shouldPinSpeaker(false, true));
        // 设备变化/首帧才重评
        check("建轨首帧必评路由", AudioRouteGate.shouldReevaluate(true, false));
        check("设备代次变化要重评", AudioRouteGate.shouldReevaluate(false, true));
        check("没变化不重评", !AudioRouteGate.shouldReevaluate(false, false));
    }

    /** 录屏卡顿修复：媒体轨必须禁止系统捕获（CarMode 对 OPPO/vivo 的做法）。 */
    /** 录屏卡顿 V311：OPPO/vivo 档用 USAGE_UNKNOWN，避开双路同音源混音。 */
    private static void testAudioUsageGate() {
        check("USAGE_UNKNOWN 常量=0", AudioUsageGate.USAGE_UNKNOWN == 0);
        // CarMode 对 OPPO/vivo 用 unknown usage（真车正常）
        check("OPPO 档用 UNKNOWN", AudioUsageGate.useUnknownUsage(VendorDetect.MODE_OPLUS));
        check("vivo 档用 UNKNOWN", AudioUsageGate.useUnknownUsage(VendorDetect.MODE_VIVO));
        // 其余档位保持默认媒体流
        check("小米档不用 UNKNOWN", !AudioUsageGate.useUnknownUsage(VendorDetect.MODE_XIAOMI));
        check("荣耀档不用 UNKNOWN", !AudioUsageGate.useUnknownUsage(VendorDetect.MODE_HONOR));
        check("peer 档不用 UNKNOWN", !AudioUsageGate.useUnknownUsage(VendorDetect.MODE_PEER));
    }

    private static void testCapturePolicyGate() {
        check("禁止捕获常量=3（ALLOW_CAPTURE_BY_NONE）", CapturePolicyGate.ALLOW_NONE == 3);
        check("3 是禁止值", CapturePolicyGate.isForbidValue(3));
        check("1（BY_ALL）不是禁止值", !CapturePolicyGate.isForbidValue(1));
        check("2（BY_SYSTEM）不是禁止值", !CapturePolicyGate.isForbidValue(2));
        // 本机外放那条轨必须禁止捕获 —— 录屏扰动的就是它
        check("本机外放轨禁止被捕获", CapturePolicyGate.shouldForbidCapture(true));
        check("非本机外放轨不强制", !CapturePolicyGate.shouldForbidCapture(false));
    }

    private static void testCastGate() {
        // 核心：首帧进不进投屏，看的是链路是否真连着，不是 linkWanted。
        check("链路连着的真首帧进投屏",
                CastGate.enterOnFirstFrame(true, false));
        // 这次要修的 bug：断开后重进 APP，缓存 IDR 重放出的假首帧不能进投屏
        check("断开后缓存重放的假首帧不进投屏",
                !CastGate.enterOnFirstFrame(false, false));
        // 退出途中的旧帧不算进投屏意图
        check("正在退出不进投屏",
                !CastGate.enterOnFirstFrame(true, true));
        check("链路断+退出 不进投屏",
                !CastGate.enterOnFirstFrame(false, true));
    }

    private static void testRtcRelink() {
        byte[] sps = new byte[]{0, 0, 0, 1, 67, -64, -33, -64};
        byte[] same = new byte[]{0, 0, 0, 1, 67, -64, -33, -64};
        byte[] changed = new byte[]{0, 0, 0, 1, 67, -64, -33, -61};

        // ★ 核心回归（21:18:36 平板重连）：页面重连后自建的活轨 + 参数集未变 -> 必须保留，
        //   不能 stopRtc 拆掉，否则页面停在 dec=rtc 等首帧直到超时回落 JPEG。
        check("重连后页面自建的活轨且参数未变则保留",
                RtcRelink.keepFreshTrack(true, true, true));
        check("参数逐字节比较：相同算相同",
                RtcRelink.sameParams(sps, same));
        check("参数逐字节比较：SPS 变了一个字节就算不同",
                !RtcRelink.sameParams(sps, changed));
        check("任一侧参数缺失算不同（宁可重建不用旧 offer）",
                !RtcRelink.sameParams(sps, null) && !RtcRelink.sameParams(null, same));

        // 只有旧轨 / 参数真的变了才拆旧建新（V291 修的换分辨率场景不能回退）
        check("重连前就存在的旧轨要拆",
                !RtcRelink.keepFreshTrack(true, false, true));
        check("参数集真的变了要拆旧建新",
                !RtcRelink.keepFreshTrack(true, true, false));
        check("轨已拆掉时谈不上保留",
                !RtcRelink.keepFreshTrack(false, true, true));
        check("三条件任一不满足都不保留",
                !RtcRelink.keepFreshTrack(false, false, false));
    }

    private static void testResDisplay() {
        // ★ 核心回归：没连着 + 有旧实测值 -> 必须走计划值（新档位），不能是旧值
        check("没连着时忽略上一轮实测值，用计划值",
                ResDisplay.source(false, false, false, true, false) == ResDisplay.SRC_PLANNED);
        check("没连着时忽略上一轮协商值，用计划值",
                ResDisplay.source(false, false, false, false, true) == ResDisplay.SRC_PLANNED);
        check("没连着时两者都有也用计划值",
                ResDisplay.source(false, false, false, true, true) == ResDisplay.SRC_PLANNED);
        // 刚改过档：pending 优先，先显示新档计划值
        check("刚改档 pending 时连着也用计划值",
                ResDisplay.source(true, true, false, true, true) == ResDisplay.SRC_PLANNED);
        check("刚改档 pending 时没连着也用计划值",
                ResDisplay.source(false, true, false, true, true) == ResDisplay.SRC_PLANNED);
        // 连着：实测 > 协商 > 计划
        check("连着且有实测值用实测",
                ResDisplay.source(true, false, false, true, true) == ResDisplay.SRC_MEASURED);
        check("连着只协商值用协商",
                ResDisplay.source(true, false, false, false, true) == ResDisplay.SRC_NEGOTIATED);
        check("连着但都没用计划",
                ResDisplay.source(true, false, false, false, false) == ResDisplay.SRC_PLANNED);
        // 浏览器模式：不认投屏的实测/协商
        check("浏览器模式忽略实测值用计划值",
                ResDisplay.source(true, false, true, true, true) == ResDisplay.SRC_PLANNED);
        check("浏览器模式没连着用计划值",
                ResDisplay.source(false, false, true, true, true) == ResDisplay.SRC_PLANNED);
    }

    /** 固定输出格式：AudioTrack 恒定 48k/2ch，采样率横跳只换重采样器、不重建轨。 */
    /**
     * 音源短暂断流保活：录屏卡顿要修的两条判据。
     *
     * 关键反转：shouldNudgePlay 必须忽略 sourceStarved —— 源端断流恢复那几秒恰恰
     * 最需要补 play()，旧逻辑拿「源端没实时送」当理由跳过，才要用户暂停续播。
     */
    /** MEDIA 音频控制帧（CarMode 协议）：0x30003=PAUSE 停、0x30004=RESUME 恢复。 */
    private static void testAudioOutFormat() {
        check("输出采样率固定 48kHz", AudioOutFormat.RATE == 48000);
        check("输出固定双声道", AudioOutFormat.CH == 2);
        check("输出固定 16bit", AudioOutFormat.BITS == 16);
        check("每帧 4 字节", AudioOutFormat.BYTES_PER_FRAME == 4);
        check("48k 双声道直接透传", !AudioOutFormat.needsResample(48000, 2));
        check("44.1k 要重采样", AudioOutFormat.needsResample(44100, 2));
        check("单声道要重采样（补成双声道）", AudioOutFormat.needsResample(48000, 1));
        check("采样率横跳不重建轨（44.1k -> 48k）",
                !AudioOutFormat.needRebuildTrack(44100, 2, 48000, 2));
        check("采样率横跳不重建轨（48k -> 44.1k）",
                !AudioOutFormat.needRebuildTrack(48000, 2, 44100, 2));
        check("声道变化也不重建轨", !AudioOutFormat.needRebuildTrack(48000, 2, 48000, 1));
        check("重采样器缓存键随采样率变",
                !AudioOutFormat.resamplerKey(44100, 2).equals(AudioOutFormat.resamplerKey(48000, 2)));
        check("重采样器缓存键随声道变",
                !AudioOutFormat.resamplerKey(48000, 1).equals(AudioOutFormat.resamplerKey(48000, 2)));
    }

    private static void testEncodeSize() {
        int[] s;

        s = EncodeSize.snap(2772, 1272);   // 现场这台手机，横屏方向
        check("2772×1272 → 2772×1272（本来就是偶数，一个像素不丢）（"
                + s[0] + "x" + s[1] + "）", s[0] == 2772 && s[1] == 1272);
        check("宽高都是偶数", s[0] % 2 == 0 && s[1] % 2 == 0);
        check("不再封顶 1920", s[0] > 1920);
        check("比例与屏幕一致（误差 <1%）", Math.abs(s[0] / (double) s[1] - 2772 / 1272.0) < 0.01);

        s = EncodeSize.snap(1272, 2772);   // 竖屏方向必须竖着报，不许翻回横屏
        check("1272×2772 → 1272×2772（竖屏宽仍是 1272，一个像素不丢）",
                s[0] == 1272 && s[1] == 2772);
        check("竖屏尺寸判为 portrait", !EncodeSize.isLandscape(s[0], s[1]));

        s = EncodeSize.snap(2773, 1273);   // 奇数向下收 1
        check("2773×1273 → 2772×1272（向下取偶数）", s[0] == 2772 && s[1] == 1272);

        s = EncodeSize.snap(2760, 1256);   // CarPToCarL 现场那台（正好都是 8 的倍数）
        check("2760×1256 原样保留", s[0] == 2760 && s[1] == 1256);

        s = EncodeSize.snap(1920, 1080);
        check("1920×1080 原样保留（标准档不凑成 1088）", s[0] == 1920 && s[1] == 1080);

        s = EncodeSize.snap(1080, 1920);
        check("1080×1920 原样保留（竖屏标准档）", s[0] == 1080 && s[1] == 1920);

        s = EncodeSize.snap(0, 0);
        check("拿不到屏幕 → 退回 CarLife 默认 1920×1080",
                s[0] == 1920 && s[1] == 1080);

        // 偶数对齐：向下取整，最多丢 1 像素
        check("对齐粒度是 2（偶数）", EncodeSize.ALIGN == 2);
        check("偶数对齐：2773 → 2772", EncodeSize.fit(2773, 1273)[0] == 2772);
        check("偶数对齐不动偶数：1080 → 1080", EncodeSize.fit(1920, 1080)[1] == 1080);
        check("偶数对齐不动 8 的倍数：2760 → 2760", EncodeSize.fit(2760, 1256)[0] == 2760);

        s = EncodeSize.fit(8000, 4000);
        check("异常超大按比例缩到 4096 内（" + s[0] + "x" + s[1] + "）",
                s[0] == 4096 && s[1] == 2048);

        s = EncodeSize.fit(1, 1);
        check("异常小值抬到下限 320×240", s[0] == 320 && s[1] == 240);

        // 「按屏幕尺寸缩放」：保持宽高比，最长边压到 1920
        s = EncodeSize.scaleToLongEdge(2772, 1272, 1920);
        check("缩放 2772×1272 → 1920×880（横屏，长边是宽）", s[0] == 1920 && s[1] == 880);
        check("缩放后仍保持原比例（误差 <1%）",
                Math.abs(s[0] / (double) s[1] - 2772 / 1272.0) < 0.01);
        check("缩放后宽高仍是偶数", s[0] % 2 == 0 && s[1] % 2 == 0);

        s = EncodeSize.scaleToLongEdge(1272, 2772, 1920);
        check("竖屏缩放 → 880×1920（长边是高）", s[0] == 880 && s[1] == 1920);

        s = EncodeSize.scaleToLongEdge(1920, 1080, 1920);
        check("本来就没超上限 → 原样 1920×1080", s[0] == 1920 && s[1] == 1080);

        s = EncodeSize.scaleToLongEdge(2772, 1272, 0);
        check("cap=0 表示不封顶 → 等于 snap", s[0] == 2772 && s[1] == 1272);

        s = EncodeSize.scaleToLongEdge(0, 0, 1920);
        check("拿不到屏幕时缩放档也退回 1920×1080", s[0] == 1920 && s[1] == 1080);

        s = EncodeSize.scaleToLongEdge(4000, 3000, 1920);
        check("4:3 缩放 → 1920×1440", s[0] == 1920 && s[1] == 1440);
    }

    private static void testParseVideoFormat() {
        // 0x10008 的 body：08 <w> 10 <h> 18 <fps>
        byte[] body = {0x08, (byte) 0x80, 0x0f, 0x10, (byte) 0xb8, 0x08, 0x18, 0x1e};
        int[] f = CarlifePlusLink.parseVideoFormat(body);
        check("0x10008 解出 1920x1080@30 → " + (f == null ? "null" : f[0] + "x" + f[1] + "@" + f[2]),
                f != null && f[0] == 1920 && f[1] == 1080 && f[2] == 30);
        check("空 body 返回 null", CarlifePlusLink.parseVideoFormat(new byte[0]) == null);
        check("缺宽高返回 null", CarlifePlusLink.parseVideoFormat(new byte[]{0x08, 0x10}) == null);
    }

    /**
     * 98311（=0x18007）的载荷。
     *
     * 载荷可以是「3 个字段 16 字节」或「4 个字段 18 字节」，多出来的
     * `field 9 needAdapterScreen=1`（tag `0x48`）就是「比例不匹配时等比适配而不是
     * 拉伸/裁切」那一位。少发它，现场看到的是「画面显示不全 + 过渡画面被拉伸」。
     *
     * 这里盯的是**字节本身**：字段号/tag 写错一个 bit，对端就当未知字段丢掉，
     * 运行时完全看不出异常（视频照样出，只是比例不对）。
     */
    private static void testEncoderInit() {
        // 默认只发前三个字段（第 9 位一开就废触控）：8 字节
        byte[] a = Pb.videoEncoderInit(1920, 1080, 30);
        check("1920x1080@30 默认 → 8 字节（只有 3 个字段）", a.length == 8);
        byte[] want = {0x08, (byte) 0x80, 0x0f, 0x10, (byte) 0xb8, 0x08, 0x18, 0x1e};
        check("字节逐个对得上", java.util.Arrays.equals(a, want));
        check("默认不写 field9（没有 48 01 尾巴）",
                a[a.length - 2] != 0x48 || a[a.length - 1] != 0x01);

        // 显式打开第 9 位：只多两字节，前面 8 字节不动
        byte[] on = Pb.videoEncoderInit(1920, 1080, 30, true);
        check("needAdapterScreen=true → 10 字节", on.length == 10);
        check("末尾两字节是 48 01", on[8] == 0x48 && on[9] == 0x01);
        byte[] head = java.util.Arrays.copyOfRange(on, 0, 8);
        check("打开第 9 位不影响前三个字段", java.util.Arrays.equals(head, a));

        // 现场尺寸：2772 本身就是偶数（只对齐到偶数），一个像素不丢
        int[] s = EncodeSize.snap(2772, 1272);
        byte[] b = Pb.videoEncoderInit(s[0], s[1], 30);
        check("2772x1272@30 默认 → 8 字节（宽占两字节 varint）", b.length == 8);
        check("以 field1 开头、field3 收尾",
                b[0] == 0x08 && b[6] == 0x18 && b[7] == 0x1e);

        // 3 字段的老包必须仍能被本端解析（回包 0x10008 就是这种）
        byte[] old = Pb.videoFormat(1920, 1080, 30);
        check("老的 3 字段包仍是 8 字节", old.length == 8);
        int[] f = CarlifePlusLink.parseVideoFormat(old);
        check("3 字段包自解析正常", f != null && f[0] == 1920 && f[1] == 1080 && f[2] == 30);
    }

    /**
     * 0x18028（模块控制）与 0x10026（模块状态）**同一套字段结构**。
     *
     * 现场日志里 0x10026 长这样：`0807 1204 0801 1000 …`（7 条，status 全 0）。
     * 参考实现在这种时候会把整张表按「全部置 1」回过去；不回，对端就认为这些模块
     * 没开。这一组同时验证「编出来的能被自己解回去」，否则回过去的是错包也无从发现。
     */
    private static void testModuleControl() {
        // 1) 先按现场那条 0x10026 的形态造一张表：2 条，status 都是 0
        byte[] status = {
                0x08, 0x02,
                0x12, 0x04, 0x08, 0x01, 0x10, 0x00,
                0x12, 0x04, 0x08, 0x02, 0x10, 0x00
        };
        java.util.List<int[]> mods = CarlifePlusLink.parseMdModules(status);
        check("解出 2 个模块", mods.size() == 2);
        check("模块号 1 / 2", mods.size() == 2 && mods.get(0)[0] == 1 && mods.get(1)[0] == 2);
        check("两个 status 都是 0（= 需要回 0x18028）",
                mods.size() == 2 && mods.get(0)[1] == 0 && mods.get(1)[1] == 0);

        // 2) 回包：全部置 1，再用同一个解析器读回来
        java.util.List<Integer> ids = new java.util.ArrayList<>();
        ids.add(1);
        ids.add(2);
        byte[] ctl = Pb.moduleControl(ids, 1);
        check("回包以「条数=2」开头", ctl.length > 2 && ctl[0] == 0x08 && ctl[1] == 0x02);
        java.util.List<int[]> back = CarlifePlusLink.parseMdModules(ctl);
        check("回包自解析出 2 条", back.size() == 2);
        check("回包 status 全是 1",
                back.size() == 2 && back.get(0)[1] == 1 && back.get(1)[1] == 1);

        // 3) 边界：空包 / 截断包不许抛（这条曾经把 onCmdFrame 整条链路带崩过）
        check("空包解出 0 条", CarlifePlusLink.parseMdModules(new byte[0]).isEmpty());
        check("null 解出 0 条", CarlifePlusLink.parseMdModules(null).isEmpty());
        check("截断包不抛异常",
                CarlifePlusLink.parseMdModules(new byte[]{0x08, 0x07, 0x12}).isEmpty());
    }

    /**
     * 对端自有档位的三条路径：**学到 → 报它 → 忘了再试探**。
     *
     * 现场背景：
     * ```
     *   Car+ 用默认档位 → 它听车机的，采纳 0x18007 里报的屏幕分辨率
     *   Car+ 用手动档位 → 它坚持自己那个，并在车机上弹「需要确认修改分辨率」
     * ```
     * 手里这个按钮点不动那个框，所以只能「下次直接报它要的尺寸」。
     * 这一组盯的就是 `encodeSize` 在这三种状态下的取值。
     */
    private static void testPeerProfile() {
        CarlifePlusLink lk = new CarlifePlusLink();
        lk.setCarScreen(2772, 1272);
        int[] e = lk.encodeSize();
        // 0.2.6 起默认**一律缩放**（不分自动/手动）：2772 的长边压到 1920，短边等比 880
        check("默认：缩放到最长边 1920（1920x880）", e[0] == 1920 && e[1] == 880);

        lk.setPeerProfile(1920, 1080);
        e = lk.encodeSize();
        check("记下对端档位后：改报 1920x1080", e[0] == 1920 && e[1] == 1080);

        lk.relearnSize();
        e = lk.encodeSize();
        check("重新试探（对端点连接）：回到默认的缩放档", e[0] == 1920 && e[1] == 880);

        lk.setPeerProfile(0, 0);
        e = lk.encodeSize();
        check("w=0 当忘掉处理：回到默认缩放档，不会把尺寸报成 0", e[0] == 1920 && e[1] == 880);

        // 第一次 setPeerProfile 之前 screenSize 还没有：不许把 encodeSize 弄成 0
        CarlifePlusLink fresh = new CarlifePlusLink();
        fresh.setPeerProfile(1600, 720);
        e = fresh.encodeSize();
        check("屏幕还不知道时报对端档位，尺寸仍是 1600x720",
                e[0] == 1600 && e[1] == 720);

        // **方向相反的对端档位不再采纳**（186 章之后）。
        //
        // 现场：车联把 1920x880（横）夹成 926x1920（竖），我们学到之后把它当成
        // 「对端手动档位」一直跟随 —— 用户看到的是「明明没改过分辨率，画面自己
        // 跳去跟随车机」。那种档位多半是对端按自己的朝向夹出来的，不是手动设置，
        // 丢掉它、按用户选的档位谈。
        CarlifePlusLink rotated = new CarlifePlusLink();
        rotated.setCarScreen(2772, 1272);
        rotated.setPeerProfile(1080, 1920);          // 记的是竖的档位，现在设置是横屏
        rotated.setCarScreen(2772, 1272);
        e = rotated.encodeSize();
        check("方向相反的对端档位不采纳（否则横屏设置会被竖档顶掉）",
                e[0] == 1920 && e[1] == 880);
        e = rotated.peerProfile();
        check("方向相反的档位被丢掉，下拉框回到缩放", e[0] == 0 && e[1] == 0);

        rotated.relearnSize();                       // 换方向时走的就是这一步
        e = rotated.encodeSize();
        check("换方向 → 重新试探，回到默认缩放档", e[0] == 1920 && e[1] == 880);

        // 首页「手机屏幕」那一行点开的下拉框靠 peerProfile() 判断「哪一项是当前值」。
        // 它必须给副本 —— 界面层拿去随便改，不能把 link 里记着的档位改掉。
        CarlifePlusLink ro = new CarlifePlusLink();
        ro.setCarScreen(2772, 1272);
        e = ro.peerProfile();
        check("没学到档位时 peerProfile 是 0x0", e[0] == 0 && e[1] == 0);

        ro.setPeerProfile(1920, 1080);
        e = ro.peerProfile();
        check("学到档位后 peerProfile 念出来的是它", e[0] == 1920 && e[1] == 1080);

        e[0] = 1;                                    // 篡改返回值
        e[1] = 1;
        int[] again = ro.peerProfile();
        check("peerProfile 给的是副本（改它不影响记着的档位）",
                again[0] == 1920 && again[1] == 1080);

        ro.relearnSize();                            // = 不再跟随车联设置
        e = ro.peerProfile();
        check("停止跟随后 peerProfile 清空", e[0] == 0 && e[1] == 0);
        ro.setSizeMode(EncodeSize.SIZE_SCREEN);      // 下拉框里选「本机屏幕」
        e = ro.encodeSize();
        check("选「本机屏幕」后报的是屏幕原生 2772x1272", e[0] == 2772 && e[1] == 1272);
        ro.setSizeMode(EncodeSize.SIZE_SCALED);      // 再选回「缩放到 1920」
        e = ro.encodeSize();
        check("再选回「缩放到 1920」→ 1920x880", e[0] == 1920 && e[1] == 880);

        // 选回去。若 relearnSize 连持久化的 w/h 一起清，下拉框就会永远写着
        // 「跟随车联设定（还没学到）」；现在 w/h 留着，界面层重新 setPeerProfile 一次就回来。
        ro.setPeerProfile(1920, 1080);
        e = ro.peerProfile();
        check("选回「跟随车联设定」后 peerProfile 又是 1920x1080",
                e[0] == 1920 && e[1] == 1080);
        e = ro.encodeSize();
        check("选回之后 0x18007 报的也是 1920x1080", e[0] == 1920 && e[1] == 1080);

        // SPS 里同方向新分辨率 = 用户在车联里改了分辨率：认作对端档位，
        // 让 0x18007 报新尺寸、回调 onPeerProfile 重握一次，重连后画面正常。
        CarlifePlusLink learn = new CarlifePlusLink();
        learn.setCarScreen(2772, 1272);
        learn.notePeerSize(1600, 720);               // 同方向，但与我们请求的 1920x880 不同
        e = learn.peerProfile();
        check("SPS 里同方向的新分辨率认作对端档位", e[0] == 1600 && e[1] == 720);
        e = learn.encodeSize();
        check("认作档位后 0x18007 报新档 1600x720", e[0] == 1600 && e[1] == 720);

        CarlifePlusLink port = new CarlifePlusLink();
        port.setCarScreen(2772, 1272);
        port.notePeerSize(926, 1920);                // 现场那一对：竖向
        e = port.peerProfile();
        check("竖向的对端尺寸只记下来、不接管", e[0] == 0 && e[1] == 0);
        e = port.encodeSize();
        check("竖向尺寸学到来之后，仍按横屏缩放 1920x880 报", e[0] == 1920 && e[1] == 880);
    }

    // ------------------------------------------------------------ 帧率提示判据

    /**
     * [28] 帧率提示的判据（{@link FpsHint}）。
     *
     * 难点全在「什么才算检测到」，下面几种口径都留下过反例：
     * ```
     *   f in 1..59     → parseVideoFormat() 的 max(1, out[3]) 把「对端没报」兜成 1，
     *                    于是弹「投屏只有 1 帧」
     *   无条件弹一次    → 60 帧的对端每次连上都挨一次劝
     *   只认协商帧率    → 协商报 30、画面明明很顺也照弹（太苛刻）
     *   只看固定窗口    → 刚连上画面是定住的（手机端发的是变率流，不动就不发帧），
     *                    这段峰值必然低 → 明明不卡也提示
     *   先证明画面在动  → 静止的那些采样点不算证据，攒够了才下结论
     *   4 秒就下结论    → V106 的前身：随手划两下就够数，60 帧档起步那几拍被判低
     *   再看够 20 秒    → V106 的做法：时间闸门 + 10 秒动画面，两个都满足才判 ——
     *                    误报是压住了，但真卡时提示要等 21 秒，用户早就滑完了
     *   连续 5 秒都低    → 现在的做法（V138）：一冲高就清零，只有「一直低」才留证据，
     *                    约 7 秒出声；20 秒那条退回成「断断续续地动」的兜底
     * ```
     * 现在的规矩分四层：(1) 峰值高过 30 就认定跑得动，不提示（不等时间）；
     * (2) 快判 `quickVerdict`：连续 QUICK_SAMPLES 个采样都低、且动过 QUICK_ACTIVE 个，
     * 立刻下「确实慢」的结论；(3) 快判说「还早」时退回 `decision` 的
     * 20 秒闸门 + ACTIVE_SAMPLES 个动画面（兜住「动一秒停一秒」）；
     * (4) 有证据之后判据只给一个「确实慢」（WARN）—— 应用读不到 Car+ 的真实档位、
     * 握手回报恒为 60，不能再按协商值分方向；也判断不了用户改没改。所以判据只给
     * 一个「确实慢」，提示文案固定把两种建议都写上，让用户自己看情况选。
     */
    private static void testFpsHint() {
        final int NONE = 0;      // 一帧都没测到
        final int P_25 = 25;
        final int P_28 = 28;
        final int P_45 = 45;
        // 「画面在动的证据」够不够：MOVED = 攒够了，STILL = 连上之后画面一直定住
        final int MOVED = FpsHint.ACTIVE_SAMPLES;
        final int STILL = 0;
        // 时间闸门：三个参数的 decision() 等价于「时间已经看够了」，下面单列一组考时间
        final long WATCHED = FpsHint.OBSERVE_MIN_MS;
        final long TOO_SOON = FpsHint.OBSERVE_MIN_MS - 1;

        // ---- V105：协商到了 60 帧档、实测却跑不到 31 帧 —— 低端机型上最常见的那种「调了也卡」
        check("协商 60、峰值 28、动过 → 确认确实慢（方向另判）",
                FpsHint.decision(60, P_28, MOVED) == FpsHint.WARN);
        check("协商 120、峰值刚好 30 → 同样确认慢（边界：没「超过」30）",
                FpsHint.decision(120, FpsHint.MEASURED_ENOUGH, MOVED) == FpsHint.WARN);
        check("协商 60、峰值 25 → 也确认慢",
                FpsHint.decision(60, P_25, MOVED) == FpsHint.WARN);
        check("协商 60、峰值 31 → 跑得动 60 档，不提示",
                FpsHint.decision(60, FpsHint.MEASURED_ENOUGH + 1, MOVED) == FpsHint.SKIP_MEASURED);
        check("协商 60、峰值 28、画面没动过 → 先等证据，别急着劝降",
                FpsHint.decision(60, P_28, STILL) == FpsHint.SKIP_STILL);
        check("协商 59、峰值 28 → 同样确认慢（判据不看协商值分方向）",
                FpsHint.decision(59, P_28, MOVED) == FpsHint.WARN);
        check("协商 60、一帧没测到且证据不足 → 继续等",
                FpsHint.decision(60, NONE, STILL) == FpsHint.SKIP_STILL);
        check("攒够了在动的采样却一帧没测到（自相矛盾）→ 不下结论",
                FpsHint.decision(60, NONE, MOVED) == FpsHint.SKIP_UNKNOWN);

        check("对端没报帧率（max(1,…) 兜成 1）→ 不提示",
                FpsHint.decision(1, NONE, MOVED) == FpsHint.SKIP_UNKNOWN);
        check("还没协商（0）→ 不提示", FpsHint.decision(0, NONE, MOVED) == FpsHint.SKIP_UNKNOWN);
        check("负数不当数值看 → 不提示", FpsHint.decision(-1, NONE, MOVED) == FpsHint.SKIP_UNKNOWN);
        check("协商 30 帧、峰值 28 → 确认慢", FpsHint.decision(30, P_28, MOVED) == FpsHint.WARN);
        check("协商 20 帧、峰值 18 → 确认慢", FpsHint.decision(20, 18, MOVED) == FpsHint.WARN);

        // ---- V79：实测峰值高过 30 帧就认定对端配的是 60 帧档
        check("协商 30 帧但实测峰 45 帧 → 不提示（放宽判据的核心）",
                FpsHint.decision(30, P_45, MOVED) == FpsHint.SKIP_MEASURED);
        check("协商 20 帧但实测峰 45 帧 → 不提示",
                FpsHint.decision(20, P_45, MOVED) == FpsHint.SKIP_MEASURED);
        check("协商没报（1）但实测峰 45 帧 → 不提示",
                FpsHint.decision(1, P_45, MOVED) == FpsHint.SKIP_MEASURED);
        check("协商 30 帧、实测峰刚好 30 → 仍然确认慢（要「超过」30）",
                FpsHint.decision(30, FpsHint.MEASURED_ENOUGH, MOVED) == FpsHint.WARN);
        check("协商 30 帧、实测峰 31 → 不提示（边界再上一格）",
                FpsHint.decision(30, FpsHint.MEASURED_ENOUGH + 1, MOVED) == FpsHint.SKIP_MEASURED);
        check("实测峰低于协商值也按实测判（25 < 30 就是测到的峰值）",
                FpsHint.decision(30, P_25, MOVED) == FpsHint.WARN);
        check("实测峰 0、证据够（矛盾输入）→ 不下结论，别凭它劝人改设置",
                FpsHint.decision(30, NONE, MOVED) == FpsHint.SKIP_UNKNOWN);

        // ---- V98：刚连上画面定住那几秒不能当「卡」的证据（手机端发的是变率流）
        check("刚连上画面定住、协商 30 → 证据不足，先不提示",
                FpsHint.decision(30, NONE, STILL) == FpsHint.SKIP_STILL);
        check("静止时偶尔漏出 3 帧、协商 30 → 仍算证据不足",
                FpsHint.decision(30, 3, STILL) == FpsHint.SKIP_STILL);
        check("差一个采样点没攒够 → 还是等（25 帧的峰值不算数）",
                FpsHint.decision(30, P_25, FpsHint.ACTIVE_SAMPLES - 1) == FpsHint.SKIP_STILL);
        check("攒够了证据、峰值 25、协商 30 → 确认慢",
                FpsHint.decision(30, P_25, MOVED) == FpsHint.WARN);
        check("证据不足但峰值已经 45 → 立刻判 60 帧档，不用等",
                FpsHint.decision(30, P_45, STILL) == FpsHint.SKIP_MEASURED);
        check("协商 60 也不跳过证据：峰值 0、画面定住 → 继续等",
                FpsHint.decision(60, NONE, STILL) == FpsHint.SKIP_STILL);
        check("协商 60、峰值 45、证据不足 → 立刻判 60 档跑得动",
                FpsHint.decision(60, P_45, STILL) == FpsHint.SKIP_MEASURED);
        check("只有「画面在动」那一段算证据：[8,30] 之内才算",
                !FpsHint.isActive(7) && FpsHint.isActive(8)
                        && FpsHint.isActive(30) && !FpsHint.isActive(31));

        // ---- V106：观测时间放宽到 20 秒（用户反馈「太容易误报」）
        check("观测才 5 秒、证据再多也先不下结论",
                FpsHint.decision(60, P_28, MOVED, 5000L) == FpsHint.SKIP_EARLY);
        check("观测差 1ms 没到 20 秒 → 还是等（边界）",
                FpsHint.decision(30, P_25, MOVED, TOO_SOON) == FpsHint.SKIP_EARLY);
        check("观测满 20 秒 → 才允许判「档位低」",
                FpsHint.decision(30, P_25, MOVED, WATCHED) == FpsHint.WARN);
        check("观测满 20 秒 → 才允许判定确实慢",
                FpsHint.decision(60, P_28, MOVED, WATCHED) == FpsHint.WARN);
        check("峰值高过 30 → 不用等满时间，立刻判 60 帧档跑得动",
                FpsHint.decision(60, P_45, STILL, 0L) == FpsHint.SKIP_MEASURED);
        check("对端没报帧率 → 也不用等满时间",
                FpsHint.decision(1, NONE, STILL, 0L) == FpsHint.SKIP_UNKNOWN);
        check("时间够了但画面没动够 → 仍是 SKIP_STILL，不是结论",
                FpsHint.decision(30, P_25, STILL, WATCHED) == FpsHint.SKIP_STILL);
        check("两个中间状态都算「继续等」：SKIP_EARLY / SKIP_STILL",
                FpsHint.isPending(FpsHint.SKIP_EARLY) && FpsHint.isPending(FpsHint.SKIP_STILL)
                        && !FpsHint.isPending(FpsHint.WARN)
                        && !FpsHint.isPending(FpsHint.ADVISE_30)
                        && !FpsHint.isPending(FpsHint.SKIP_MEASURED)
                        && !FpsHint.isPending(FpsHint.SKIP_UNKNOWN));

        check("七种结论都有说明文案",
                FpsHint.describe(FpsHint.SKIP_UNKNOWN).length() > 0
                        && FpsHint.describe(FpsHint.SKIP_MEASURED).length() > 0
                        && FpsHint.describe(FpsHint.SKIP_EARLY).length() > 0
                        && FpsHint.describe(FpsHint.SKIP_STILL).length() > 0
                        && FpsHint.describe(FpsHint.WARN).length() > 0
                        && FpsHint.describe(FpsHint.ADVISE_30).length() > 0);

        // ---- V138：快判（连续低），解决「弹窗太慢」—— 20 秒的闸门留成兜底
        final int FEW = FpsHint.QUICK_SAMPLES - 1;      // 差一个采样
        final int ENOUGH = FpsHint.QUICK_SAMPLES;       // 攒满
        final int ENOUGH_MOVING = FpsHint.QUICK_ACTIVE; // 其中动过几个
        final int NOT_MOVING = FpsHint.QUICK_ACTIVE - 1;// 动得不够
        check("连续低攒满、且动过 → 立刻确认慢（不等 20 秒）",
                FpsHint.quickVerdict(60, ENOUGH, ENOUGH_MOVING) == FpsHint.WARN);
        check("连续低攒满、且动过 → 立刻确认慢",
                FpsHint.quickVerdict(30, ENOUGH, ENOUGH_MOVING) == FpsHint.WARN);
        check("连续低差一个采样 → 还早，继续等（边界）",
                FpsHint.quickVerdict(30, FEW, ENOUGH_MOVING) == FpsHint.SKIP_EARLY);
        check("采样够但画面没怎么动 → 证据不足，不算「卡」",
                FpsHint.quickVerdict(30, ENOUGH, NOT_MOVING) == FpsHint.SKIP_STILL);
        check("对端没报帧率（0 / 1）→ 快判也不提示",
                FpsHint.quickVerdict(0, ENOUGH, ENOUGH_MOVING) == FpsHint.SKIP_UNKNOWN
                        && FpsHint.quickVerdict(1, ENOUGH, ENOUGH_MOVING) == FpsHint.SKIP_UNKNOWN);
        check("快判窗口比原来的 20 秒闸门短得多（否则「太慢」没修掉）",
                FpsHint.QUICK_SAMPLES * 1000L * 3 < FpsHint.OBSERVE_MIN_MS);

        // ---- V262：判据只判「确实慢」、不分方向（读不到档位，也判断不了用户改没改）
        check("判据不按协商值分方向：60 与 30 同样只返回 WARN",
                FpsHint.decision(60, P_28, MOVED) == FpsHint.decision(30, P_28, MOVED)
                        && FpsHint.decision(60, P_28, MOVED) == FpsHint.WARN);
        check("确实慢算结论、不算「继续等」",
                !FpsHint.isPending(FpsHint.WARN));

        // ---- V80：提示里那个数字要说清是 20 还是 30 帧（Car+ 有三档）
        check("协商 20 + 实测峰 20 → 20 帧档",
                FpsHint.tier(20, 20) == FpsHint.TIER_20);
        check("协商 30 + 实测峰 30 → 30 帧档",
                FpsHint.tier(30, 30) == FpsHint.TIER_30);
        check("协商 30 + 实测峰 18 → 按实测算 20 帧档（协商值可能虚报）",
                FpsHint.tier(30, 18) == FpsHint.TIER_20);
        check("协商 20 + 实测峰 28 → 按实测算 30 帧档",
                FpsHint.tier(20, 28) == FpsHint.TIER_30);
        check("实测峰正好 24 算 20 帧档（分界在「超过 24」）",
                FpsHint.tier(30, 24) == FpsHint.TIER_20);
        check("实测峰 25 算 30 帧档",
                FpsHint.tier(30, 25) == FpsHint.TIER_30);
        check("实测峰 45 → 60 帧档",
                FpsHint.tier(30, 45) == FpsHint.TIER_60);
        check("一帧没测到时退回协商值：60 → 60 档",
                FpsHint.tier(60, NONE) == FpsHint.TIER_60);
        check("一帧没测到时退回协商值：30 → 30 档",
                FpsHint.tier(30, NONE) == FpsHint.TIER_30);
        check("一帧没测到时退回协商值：20 → 20 档",
                FpsHint.tier(20, NONE) == FpsHint.TIER_20);
        check("既没测到也没报 → 不冒充任何档位",
                FpsHint.tier(1, NONE) == FpsHint.TIER_UNKNOWN
                        && FpsHint.tier(0, 0) == FpsHint.TIER_UNKNOWN);
    }

    // ------------------------------------------------------------ 新逻辑：视频 ACK 压/放

    /**
     * 这一组是独立版新增的：{@code 0x18009} 是编码器的点火开关，
     * 画面没就绪时必须压住。这里只验证「没有待发 ACK 时不会被误发」这条边界 ——
     * 真发出去要靠 socket，桌面测不了。
     */
    private static void testVideoAckHold() {
        CarlifePlusLink link = new CarlifePlusLink();
        check("初始没有待发的 0x18009", !link.videoAckHeld());
        check("没握到手时不算已点火", !link.videoStarted());
        check("没有待发包时 flush 是空操作", !link.flushVideoInit("自测"));
        check("协商格式未收到时为 null", link.videoFormat() == null);
        link.setHoldVideoAck(true);
        check("压住状态可以设置（无副作用）", !link.videoAckHeld());
        link.setHoldVideoAck(false);
        check("放开也不会凭空发东西", !link.videoStarted());
    }

    // ------------------------------------------------------------ H.264

    /**
     * 日志证据：一帧被切成三块发过来，三块的 ts 完全相同（秒级）。
     * 所以分帧只能靠 slice 头的 first_mb_in_slice（0 = 新图的第一块）。
     */
    private static void testAvcStreamFrameSplit() {
        final List<byte[]> aus = new ArrayList<>();
        final List<Integer> counts = new ArrayList<>();
        AvcStream s = new AvcStream((au, ts, chunks) -> {
            aus.add(au);
            counts.add(chunks);
        });

        ByteArrayOutputStream c1 = new ByteArrayOutputStream();
        c1.write(nal(7, 6), 0, 4 + 6);
        c1.write(nal(8, 3), 0, 4 + 3);
        c1.write(sliceNal(5, 0, 8), 0, 4 + 1 + 8);
        s.feed(c1.toByteArray(), 1792480110L);
        check("首块（含 SPS/PPS/IDR）不立刻收口", aus.isEmpty());

        s.feed(sliceNal(5, 20, 8), 1792480110L);
        s.feed(sliceNal(5, 40, 8), 1792480110L);
        check("同一秒的三块不会被 ts 拆开", aus.isEmpty());

        s.feed(sliceNal(1, 0, 8), 1792480111L);
        check("first_mb_in_slice=0 触发收口 aus=" + aus.size(), aus.size() == 1);
        check("收口帧由 3 块拼成（got " + counts.get(0) + "）", counts.get(0) == 3);
        check("收口帧是 Annex-B", AvcStream.startsWithStartCode(aus.get(0), 0));
        check("收口帧里带 SPS", AvcStream.findNal(aus.get(0), 7) != null);

        s.flush();
        check("flush 收口最后一帧", aus.size() == 2 && counts.get(1) == 1);
        check("总帧数 = " + s.units(), s.units() == 2);
        check("SPS 已缓存", s.sps() != null);
    }

    /**
     * <b>块边界不决定帧边界</b>。
     *
     * <p>旧实现只在「这一块的第一个 VCL 恰好是 first_mb=0」时收口。真机上见过两种翻车方式：
     * <pre>
     *   一块里塞了两张图      → 只收口一张，另一张被留在缓冲里等下一块
     *   一块 = 上一张的尾巴 + 下一张的头 → 永远不收口，攒出 203KB 的「一帧」
     * </pre>
     * 结果都一样：帧边界错位，硬解<b>不报错、只是再也不吐帧</b>（切引擎后定住就是这么来的）。
     * 现在的实现是在缓冲区里找图起点，和块怎么切无关 —— 这三条用例钉的就是它。
     */
    private static void testAvcStreamChunkIndependent() {
        // A. 一块里塞两张图：第一张必须当场吐出来，且不带第二张的字节
        List<byte[]> aus = new ArrayList<>();
        AvcStream a = new AvcStream((au, ts, n) -> aus.add(au));
        a.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8), sliceNal(5, 20, 8),
                sliceNal(1, 0, 8), sliceNal(1, 5, 8)), 1L);
        check("一块两张图：先吐第一张（got " + aus.size() + "）", aus.size() == 1);
        check("第一张正好 2 个 VCL（没把第二张带进来）",
                aus.size() == 1 && vclCount(aus.get(0)) == 2);
        check("第一张含 SPS", aus.size() == 1 && AvcStream.findNal(aus.get(0), 7) != null);
        a.flush();
        check("flush 后第二张也出来了", aus.size() == 2 && vclCount(aus.get(1)) == 2);

        // B. 一块 = 上一张的尾巴（后继 slice）+ 下一张的头：以前这种块永远不收口
        aus.clear();
        AvcStream b = new AvcStream((au, ts, n) -> aus.add(au));
        b.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)), 1L);
        check("只有图1 的头：先不收口", aus.isEmpty());
        b.feed(cat(sliceNal(5, 20, 8), sliceNal(1, 0, 8)), 1L);
        check("图1 的尾巴一进来就收口（got " + aus.size() + "）", aus.size() == 1);
        check("图1 不含图2 的字节（2 个 VCL）",
                aus.size() == 1 && vclCount(aus.get(0)) == 2);
        b.feed(sliceNal(1, 8, 8), 1L);
        b.flush();
        check("图2 单独成帧", aus.size() == 2 && vclCount(aus.get(1)) == 2);

        // C. 换 Surface 后 requestResync：半张图必须丢掉，而且**后面那张 P 图也不能喂**。
        //
        //    它参考的正是被丢掉的那半张图 —— 喂进去硬解不会报错，只会把残差贴在错的
        //    参考上（花屏），而且一路传到下一个 IDR。所以这里改成「等关键帧」。
        aus.clear();
        AvcStream c = new AvcStream((au, ts, n) -> aus.add(au));
        c.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)), 1L);
        c.requestResync();
        c.feed(sliceNal(5, 20, 8), 1L);
        check("清掉尾巴后，半张图不会被当成一帧", aus.isEmpty());
        c.feed(sliceNal(1, 0, 8), 1L);
        c.flush();
        check("参考链断过之后 P 图不许放行（否则一直花到下一个 IDR）", aus.isEmpty());
        check("等关键帧时闸门是关着的", c.awaitingKey());
        c.feed(sliceNal(5, 0, 8), 1L);
        c.flush();
        check("关键帧到了才重新放行",
                aus.size() == 1 && vclCount(aus.get(0)) == 1);
        check("放行之后闸门自己打开", !c.awaitingKey());
        check("参数集没被清掉（切后台不换流，不会再收到 SPS）",
                c.sps() != null && c.pps() != null);
    }

    /**
     * <b>「以关键帧开头」和「里面含关键帧」不是一回事</b>。
     *
     * <p>真机日志里每次重建解码器都在重放一段 192KB 的「关键帧」，然后硬解一帧都不吐。
     * 原因就是旧代码用 {@code isIdr()}（扫到 IDR 就算）缓存，把「P 图的尾巴 + 下一张 IDR」
     * 也存了进去 —— 拿它叫醒新解码器，解码器最先收到的是一张<b>没有参考帧的 P 图</b>。
     */
    private static void testStartsWithIdr() {
        check("SPS+PPS+IDR：以关键帧开头",
                AvcStream.startsWithIdr(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8))));
        check("裸 IDR 切片：以关键帧开头", AvcStream.startsWithIdr(sliceNal(5, 0, 8)));
        check("先 P 后 IDR：不算（旧 isIdr 会误判成是）",
                !AvcStream.startsWithIdr(cat(sliceNal(1, 0, 8), sliceNal(5, 0, 8))));
        check("旧判据 isIdr 确实会误判，所以不能再用它缓存",
                AvcStream.isIdr(cat(sliceNal(1, 0, 8), sliceNal(5, 0, 8))));
        check("只有参数集：不算", !AvcStream.startsWithIdr(cat(nal(7, 6), nal(8, 3))));
        check("只有 P 切片：不算", !AvcStream.startsWithIdr(sliceNal(1, 0, 8)));
        check("null / 太短：不算",
                !AvcStream.startsWithIdr(null) && !AvcStream.startsWithIdr(new byte[]{0, 0, 1}));
    }

    /** 日志要能一眼看出「一段里塞了几张图」，不用去数起始码。 */
    private static void testNalTypes() {
        String one = AvcStream.nalTypes(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)));
        check("一张图：3 个 NAL／1 张图（got " + one + "）", one.contains("3 NALs / 1 picture"));
        String three = AvcStream.nalTypes(cat(nal(7, 6), sliceNal(5, 0, 8),
                sliceNal(1, 0, 8), sliceNal(1, 0, 8)));
        check("三张图要被数出来（got " + three + "）", three.contains("4 NALs / 3 pictures"));
        check("类型顺序可读（got " + one + "）", one.startsWith("7,8,5"));
    }

    /**
     * 闸门：换解码器之后只放行关键帧。
     *
     * <p>不这么做的后果真机上见过 —— 新解码器先吃到 P 帧，从此安静地一帧都不吐，
     * 换解码器、换 media3、换 SurfaceView 全都救不回来。
     */
    private static void testAwaitKeyGate() {
        List<byte[]> aus = new ArrayList<>();
        AvcStream s = new AvcStream((au, ts, n) -> aus.add(au));
        s.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)), 1L);
        s.feed(sliceNal(1, 0, 8), 1L);
        check("默认不拦（正常起播时 P 帧照常喂）aus=" + aus.size(), aus.size() == 1);

        // 闸门关：接下来丢掉那张被缓冲的 P 图，再丢两张新来的 P 图
        aus.clear();
        s.awaitKeyframe();
        check("闸门已关", s.awaitingKey());
        s.feed(sliceNal(1, 0, 8), 1L);
        s.feed(sliceNal(1, 0, 8), 1L);
        check("闸门关着：P 帧一帧都不放行（got " + aus.size() + "）", aus.isEmpty());
        check("丢弃数被记下来了（got " + s.keysWaited() + "）", s.keysWaited() >= 2);

        // 关键帧进来后，要等「下一张图」把它顶出来（收口永远是差一块的，这是设计）
        s.feed(sliceNal(5, 0, 8), 1L);
        s.feed(sliceNal(1, 0, 8), 1L);
        check("等到 IDR 就放行（got " + aus.size() + "）", aus.size() == 1);
        check("放行的是那张 IDR", aus.size() == 1 && AvcStream.startsWithIdr(aus.get(0)));
        check("放行之后闸门自己开", !s.awaitingKey());
        s.flush();
        check("之后 P 帧照常进（got " + aus.size() + "）", aus.size() == 2);
    }

    /** 缓存的关键帧必须能单独拿去喂新解码器：自带参数集、可从 null 清掉。 */
    private static void testKeyCacheHygiene() {
        AvcStream s = new AvcStream((au, ts, n) -> {
        });
        s.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)), 1L);
        s.feed(sliceNal(1, 0, 8), 1L);
        byte[] idr = s.lastIdr();
        check("关键帧已缓存", idr != null && AvcStream.startsWithIdr(idr));
        check("缓存带 SPS/PPS（换引擎后另一套 csd 靠不住）",
                idr != null && AvcStream.findNal(idr, 7) != null
                        && AvcStream.findNal(idr, 8) != null);

        // 只有 P 帧流过时，缓存不能被覆盖掉
        byte[] before = s.lastIdr();
        s.feed(sliceNal(1, 0, 8), 1L);
        s.feed(sliceNal(1, 0, 8), 1L);
        check("P 帧不会覆盖关键帧缓存", s.lastIdr() == before);

        s.clearIdr();
        check("clearIdr 之后没有可重放的旧帧（否则会一直重放同一段坏字节）",
                s.lastIdr() == null);
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.write(p, 0, p.length);
        }
        return o.toByteArray();
    }

    private static int vclCount(byte[] au) {
        int n = 0;
        for (int[] r : AvcStream.nals(au)) {
            int t = au[r[0]] & 0x1f;
            if (t == 1 || t == 5) {
                n++;
            }
        }
        return n;
    }

    private static void testAvcStreamNormalize() {        byte[] annexb = sliceNal(1, 0, 4);
        check("原生 Annex-B 不改", AvcStream.kindOf(annexb) == 0);

        byte[] junk = new byte[annexb.length + 3];
        junk[0] = 0x12;
        junk[1] = 0x34;
        junk[2] = 0x56;
        System.arraycopy(annexb, 0, junk, 3, annexb.length);
        check("前导字节被裁", AvcStream.kindOf(junk) == 1);
        check("裁完从起始码开始",
                AvcStream.startsWithStartCode(AvcStream.normalize(junk), 0));

        byte[] payload = {0x41, 1, 2, 3, 4};
        byte[] avcc = new byte[4 + payload.length];
        avcc[3] = (byte) payload.length;
        System.arraycopy(payload, 0, avcc, 4, payload.length);
        check("AVCC 认出来并转换", AvcStream.kindOf(avcc) == 2);
        byte[] back = AvcStream.normalize(avcc);
        check("AVCC→Annex-B", AvcStream.startsWithStartCode(back, 0)
                && back.length == payload.length + 4);
    }

    /** HEVC 关键帧检测：NAL type 16~21 = IRAP；参数集跳过；普通 P 图不算。 */
    private static void testHevcKeyframeDetect() {
        // VPS(32),SPS(33),PPS(34) 后面跟 IDR_W_RADL(19) → 关键帧
        byte[] idr = hevcAu(new int[]{32, 33, 34, 19});
        check("HEVC 参数集+IDR 是关键帧", AvcStream.startsWithHevcKeyframe(idr));
        // 只有 IDR
        check("HEVC 裸 IDR 是关键帧",
                AvcStream.startsWithHevcKeyframe(hevcAu(new int[]{19})));
        // IDR_N_LP(20) 也算
        check("HEVC IDR_N_LP 是关键帧",
                AvcStream.startsWithHevcKeyframe(hevcAu(new int[]{20})));
        // 参数集 + TRAIL_R(1) → 不是关键帧
        byte[] p = hevcAu(new int[]{32, 33, 34, 1});
        check("HEVC 参数集+P图不是关键帧", !AvcStream.startsWithHevcKeyframe(p));
        // CRA_NUT(21) 算
        check("HEVC CRA 是关键帧",
                AvcStream.startsWithHevcKeyframe(hevcAu(new int[]{21})));
        // 空/太短
        check("HEVC 空帧不是关键帧", !AvcStream.startsWithHevcKeyframe(null)
                && !AvcStream.startsWithHevcKeyframe(new byte[]{0, 0, 1}));
    }

    /** 拼一段 HEVC Annex-B：每个 NAL = 00 00 00 01 + (type<<1) + 两个占位字节。 */
    private static byte[] hevcAu(int[] types) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int t : types) {
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write((t << 1) & 0xff);
            out.write(0x01); out.write(0x02);
        }
        return out.toByteArray();
    }

    private static void testSpsParse() {
        int[] a = H264Sps.parse(sps(66, 1280, 720, false));
        check("SPS baseline 1280x720 → " + str(a), a != null && a[0] == 1280 && a[1] == 720);

        int[] b = H264Sps.parse(sps(100, 1256, 2620, true));
        check("SPS high 1256x2620（带裁剪）→ " + str(b),
                b != null && b[0] == 1256 && b[1] == 2620);

        byte[] one = sps(66, 640, 480, false);
        byte[] annexb = new byte[4 + one.length];
        annexb[3] = 1;
        System.arraycopy(one, 0, annexb, 4, one.length);
        int[] c = H264Sps.findInAnnexB(annexb);
        check("从 Annex-B 里找 SPS → " + str(c), c != null && c[0] == 640 && c[1] == 480);

        check("不是 SPS 返回 null",
                H264Sps.parse(new byte[]{0x41, 1, 2, 3, 4, 5, 6, 7, 8}) == null);
    }

    // ------------------------------------------------------------ 触摸

    private static void testTouchMap() {
        int[] fit = TouchMap.layerSize(2400, 1080, 1256, 2620, TouchMap.MODE_FIT);
        check("适应：高度占满 1080", fit[1] == 1080);
        check("适应：宽度等比 " + fit[0],
                Math.abs(fit[0] - Math.round(1256 * (1080.0 / 2620))) <= 1);

        int left = (2400 - fit[0]) / 2;
        int top = (1080 - fit[1]) / 2;

        int[] mid = TouchMap.toVideo(left + fit[0] / 2f, top + fit[1] / 2f,
                left, top, fit[0], fit[1], 1256, 2620);
        check("中心点 ≈ (628,1310) → " + mid[0] + "," + mid[1],
                Math.abs(mid[0] - 628) <= 1 && Math.abs(mid[1] - 1310) <= 1);

        int[] tl = TouchMap.toVideo(left, top, left, top, fit[0], fit[1], 1256, 2620);
        check("左上角 = 0,0", tl[0] == 0 && tl[1] == 0);

        int[] br = TouchMap.toVideo(left + fit[0], top + fit[1],
                left, top, fit[0], fit[1], 1256, 2620);
        check("右下角钳到 1255,2619 → " + br[0] + "," + br[1], br[0] == 1255 && br[1] == 2619);

        // 拉伸：层就是父容器，横竖各自拉满（不变形才怪，但这是期望的效果）
        int[] stretch = TouchMap.layerSize(2400, 1080, 1256, 2620, TouchMap.MODE_STRETCH);
        check("拉伸：等于父容器", stretch[0] == 2400 && stretch[1] == 1080);
        int[] smid = TouchMap.toVideo(1200, 540, 0, 0, 2400, 1080, 1256, 2620);
        check("拉伸：屏幕中心 = 画面中心 → " + smid[0] + "," + smid[1],
                Math.abs(smid[0] - 628) <= 1 && Math.abs(smid[1] - 1310) <= 1);
        int[] sbr = TouchMap.toVideo(2399, 1079, 0, 0, 2400, 1080, 1256, 2620);
        check("拉伸：右下角只差最后一行（1079/1080）→ " + sbr[0] + "," + sbr[1],
                sbr[0] == 1255 && sbr[1] == 2618);
        int[] sbr0 = TouchMap.toVideo(2400, 1080, 0, 0, 2400, 1080, 1256, 2620);
        check("拉伸：贴边钳到 1255,2619 → " + sbr0[0] + "," + sbr0[1],
                sbr0[0] == 1255 && sbr0[1] == 2619);
        // 尺寸未知时两种模式都不许返回 0 尺寸（会除以 0）
        int[] unknown = TouchMap.layerSize(1000, 500, 0, 0, TouchMap.MODE_FIT);
        check("尺寸未知：退回父容器", unknown[0] == 1000 && unknown[1] == 500);
        check("父容器为 0：返回 1x1", TouchMap.layerSize(0, 0, 100, 100,
                TouchMap.MODE_FIT)[0] == 1);

        check("黑边不算画面", !TouchMap.inside(0, 0, 100, 0, 50, 50));
        check("画面内算画面", TouchMap.inside(120, 20, 100, 0, 50, 50));
    }

    private static void testCarlifeTouch() {
        check("DOWN = 0x68002", CarlifeTouch.msgId(0) == 0x68002);
        check("MOVE = 0x68004", CarlifeTouch.msgId(1) == 0x68004);
        check("UP   = 0x68003", CarlifeTouch.msgId(2) == 0x68003);
        check("touch body " + hex(CarlifeTouch.body(0x1234, 0x0abc)),
                hex(CarlifeTouch.body(0x1234, 0x0abc)).equals("08b42410bc15"));
        check("尺寸上限 0x2000", CarlifeTouch.validSize(8192, 8192)
                && !CarlifeTouch.validSize(8193, 100) && !CarlifeTouch.validSize(0, 100));

        // 硬按键：Car+ 的模态提示挡触摸时的另一条路（0x68008，body {1: keycode}）
        check("HARD_KEY = 0x68008", CarlifeTouch.MSG_HARD_KEY == 0x68008);
        // CarLife 表 10.6-1：HOME=1、BACK=14，不是 Android KeyEvent 的 3/4
        check("硬按键 BACK body = 080e", hex(CarlifeTouch.hardKeyBody(CarlifeTouch.KEY_BACK))
                .equals("080e"));
        check("硬按键 HOME body = 0801", hex(CarlifeTouch.hardKeyBody(CarlifeTouch.KEY_HOME))
                .equals("0801"));
        check("硬按键 MEDIA body = 0809", hex(CarlifeTouch.hardKeyBody(CarlifeTouch.KEY_MEDIA))
                .equals("0809"));

        // ---- 多指：复合动作 0x68001，负载 {1: action, 2: x, 3: y}
        //
        // 单点通道的负载只有 {x, y}，没有指针概念 —— 双指缩放发不出去，
        // 只能靠这条通道把「第几根手指」编进 action 的高字节。
        check("ACTION(多指) = 0x68001", CarlifeTouch.MSG_ACTION == 0x68001);
        check("动作码与 MotionEvent 一致",
                CarlifeTouch.ACTION_DOWN == 0 && CarlifeTouch.ACTION_UP == 1
                        && CarlifeTouch.ACTION_MOVE == 2
                        && CarlifeTouch.ACTION_POINTER_DOWN == 5
                        && CarlifeTouch.ACTION_POINTER_UP == 6);
        check("指针索引进高字节：POINTER_DOWN 手指1 = 261",
                CarlifeTouch.withPointer(CarlifeTouch.ACTION_POINTER_DOWN, 1) == 261);
        check("指针索引进高字节：POINTER_UP 手指1 = 262",
                CarlifeTouch.withPointer(CarlifeTouch.ACTION_POINTER_UP, 1) == 262);
        check("手指0 的 POINTER_DOWN 仍是 5（索引 0 不脏化动作码）",
                CarlifeTouch.withPointer(CarlifeTouch.ACTION_POINTER_DOWN, 0) == 5);
        check("动作码是可以超过 127 的 varint（261 → 0x85 0x02）",
                hex(CarlifeTouch.actionBody(261, 0, 0)).equals("08850210001800"));
        check("复合动作 body " + hex(CarlifeTouch.actionBody(261, 100, 200)),
                hex(CarlifeTouch.actionBody(261, 100, 200)).equals("088502106418c801"));
        check("ACTION_UP 的 body", hex(CarlifeTouch.actionBody(1, 7, 9))
                .equals("080110071809"));
        check("坐标是负数也不会写出坏 varint（钳到 0）",
                hex(CarlifeTouch.actionBody(2, -5, -1)).equals("080210001800"));

        // MOVE 只能用不带索引的 action=2。两次现场对照：
        //   action=2 + 两根交替 → 能动能缩，但坐标轮流灌进「当前指针」→ 旋转
        //   action=258 + 只发一根 → 画面完全不动（对端严格匹配 0/1/2/5/6）
        // 所以正解是 action=2 + 每帧只发一根，索引只留给 POINTER_DOWN/UP。
        check("MOVE 是不带索引的 2（带索引 258 会被对端整条丢弃）",
                CarlifeTouch.ACTION_MOVE == 2
                        && CarlifeTouch.withPointer(CarlifeTouch.ACTION_MOVE, 1) == 258);
        check("MOVE body 仍是两字段 {1:2, 2:x, 3:y}",
                hex(CarlifeTouch.actionBody(CarlifeTouch.ACTION_MOVE, 10, 20))
                        .equals("0802100a1814"));

        // 双指：官方 `CarlifeTouchAction` 的 4/5 字段就是第二根手指。
        // 一条消息带两个触点 —— 只填 x,y 的话对端永远只有一个点在动，
        // 发多少条 MOVE 都缩放不了（前几版就是这么失败的）。
        check("单指时第 4、5 字段不出现",
                hex(CarlifeTouch.actionBody(0, 10, 20)).equals("0800100a1814"));
        check("双指 body 带 pointerx/pointery " + hex(CarlifeTouch.actionBody(2, 100, 200, 300, 400)),
                hex(CarlifeTouch.actionBody(2, 100, 200, 300, 400))
                        .equals("0802106418c80120ac02289003"));
        check("只填 pointerx 不填 pointery 也不会写坏（tag 4 单独出现）",
                hex(CarlifeTouch.actionBody(2, 1, 2, 3, -1)).equals("0802100118022003"));
    }

    private static void testAesKey() {
        check("16B 直接用", Aes.normalizeKey(new byte[16]).length == 16);
        check("32B 直接用", Aes.normalizeKey(new byte[32]).length == 32);
        check("非标准长度取前 16B", Aes.normalizeKey(new byte[40]).length == 16);
        check("null 返回 null", Aes.normalizeKey(null) == null);
    }

    // ------------------------------------------------------------ 工具

    private static String str(int[] a) {
        return a == null ? "null" : a[0] + "x" + a[1];
    }

    /** Annex-B 帧：4 字节起始码 + NAL 头 + body。 */
    /** 去掉起始码的裸 NAL（SPS/PPS 字段就是这么存的）。 */
    private static byte[] raw(int type, int bodyLen) {
        byte[] full = nal(type, bodyLen);
        return java.util.Arrays.copyOfRange(full, 4, full.length);
    }

    private static void testEveryIdrCarriesParams() {
        List<byte[]> aus = new ArrayList<>();
        AvcStream s = new AvcStream((au, ts, n) -> aus.add(au));

        // 拼帧是「下一张图起头时才收口上一张」，所以每喂一张，上一张才会吐出来。
        // 图 1：参数集就在流里（对端只有这一帧会这么做）
        s.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)), 1L);
        // 图 2：裸 IDR —— 这才是实机 99% 的情况（日志里全是 5）
        s.feed(sliceNal(5, 0, 8), 1L);
        check("图 1 照旧是 7,8,5（不重复塞）（got " + AvcStream.nalTypes(aus.get(0)) + "）",
                AvcStream.nalTypes(aus.get(0)).equals("7,8,5 (3 NALs / 1 picture)"));

        aus.clear();
        s.feed(sliceNal(1, 0, 8), 1L);
        byte[] bareIdr = sliceNal(5, 0, 8);
        check("裸 IDR 出闸时已补成 7,8,5（got " + AvcStream.nalTypes(aus.get(0)) + "）",
                AvcStream.nalTypes(aus.get(0)).startsWith("7,8,5"));
        check("补完还是 1 张图（got " + AvcStream.nalTypes(aus.get(0)) + "）",
                AvcStream.nalTypes(aus.get(0)).contains("/ 1 picture"));
        check("补完仍是「以关键帧开头」", AvcStream.startsWithIdr(aus.get(0)));
        int extra = (s.sps() == null ? 0 : s.sps().length + 4)
                + (s.pps() == null ? 0 : s.pps().length + 4);
        check("长度 = 裸的 + 参数集（+" + extra + "B）",
                aus.get(0).length == bareIdr.length + extra && extra > 0);

        // P 帧一个字节都不许多
        aus.clear();
        s.feed(sliceNal(1, 0, 8), 1L);
        check("P 图不补参数集（got " + AvcStream.nalTypes(aus.get(0)) + "）",
                AvcStream.nalTypes(aus.get(0)).startsWith("1 ("));

        // 重放用的那份和真正喂下去的那份，必须是同一种字节
        byte[] k = s.keyWithParams();
        check("缓存的关键帧与喂下去的一致（都带参数集）",
                k != null && AvcStream.nalTypes(k).startsWith("7,8,5"));
    }

    // ------------------------------------------------------------ TTS 取证

    private static byte[] pcm(int len, int first2, int seed) {
        byte[] b = new byte[len];
        b[0] = (byte) ((first2 >> 8) & 0xff);
        b[1] = (byte) (first2 & 0xff);
        for (int i = 2; i < len; i++) {
            b[i] = (byte) ((i * 37 + seed) & 0xff);
        }
        return b;
    }

    /**
     * 取证统计的判定必须「只靠长度/间隔/首字节」就能分开三种载荷 ——
     * 这正是敢把「猜格式」换成「看证据」的前提。
     */
    private static void testTtsStat() {
        long t = 100000;

        // ① 定长 1024B、首 2 字节每块都变、间隔 32ms → 裸 PCM 分包（32KB/s ≈ 16k 单声道）
        TtsStat a = new TtsStat();
        for (int i = 0; i < 100; i++) {
            a.add(1024, pcm(1024, 0x0100 + i, i), 3000, t);
            t += 32;
        }
        String va = a.verdict();
        check("定长 1024B 判成定长：" + va, va.contains("fixed length 1024B"));
        check("首 2 字节每块都变 → 判成裸 PCM", va.contains("raw PCM packets"));
        check("不算「有帧头」", !va.contains("header has to be stripped"));
        double k = a.kbPerSec();
        check("字节速率算得对（" + Math.round(k) + "KB/s ≈ 31）", k > 29 && k < 34);
        check("间隔算得对（" + Math.round(a.gapMs()) + "ms ≈ 32）",
                Math.abs(a.gapMs() - 32) < 0.6);

        // ② 定长 + 首 2 字节恒定 → 有帧头（magic），要剥
        TtsStat b = new TtsStat();
        for (int i = 0; i < 40; i++) {
            b.add(1024, pcm(1024, 0x5a5a, i), 3000, t + i * 32L);
        }
        check("首 2 字节恒定 → 判成有帧头：" + b.verdict(), b.verdict().contains("header has to be stripped"));
        check("帧头值写进结论", b.verdict().contains("0x5a5a"));
        check("headStable()", b.headStable());

        // ③ 变长 → 容器/编码流，压根不该按 PCM 播
        TtsStat c = new TtsStat();
        int[] lens = {300, 512, 180, 700, 420, 260};
        for (int i = 0; i < 60; i++) {
            c.add(lens[i % lens.length], pcm(lens[i % lens.length], 0x1234 + i, i), 4000, t + i * 20L);
        }
        check("变长 → 判成容器/编码流：" + c.verdict(),
                c.verdict().contains("variable length") && c.verdict().contains("not raw PCM"));

        // ④ 样本太少不下结论（1~3 块就下结论只会误导）
        TtsStat d = new TtsStat();
        d.add(1024, pcm(1024, 1, 1), 3000, t);
        d.add(1024, pcm(1024, 2, 2), 3000, t + 32);
        check("2 块不下结论", d.verdict().contains("too few samples"));

        // ⑤ 没数据 / reset
        TtsStat e = new TtsStat();
        check("没数据时明确说没数据", e.verdict().contains("no data yet"));
        e.add(100, pcm(100, 1, 1), 1000, t);
        e.reset();
        check("reset 后块数归零", e.blocks() == 0 && e.verdict().contains("no data yet"));

        // ⑥ 定长判定阈值：8 块里 7 块相同（0.875）算定长，3/4（0.75）不算
        TtsStat f = new TtsStat();
        for (int i = 0; i < 7; i++) {
            f.add(1024, pcm(1024, i, i), 2000, t + i * 32L);
        }
        f.add(900, pcm(900, 9, 9), 2000, t + 8 * 32L);
        check("7/8 同长度 → 定长（" + f.verdict() + "）", f.verdict().contains("fixed length"));
        TtsStat g = new TtsStat();
        for (int i = 0; i < 3; i++) {
            g.add(1024, pcm(1024, i, i), 2000, t + i * 32L);
        }
        g.add(700, pcm(700, 9, 9), 2000, t + 4 * 32L);
        check("3/4 同长度 → 不算定长（" + g.verdict() + "）", !g.verdict().contains("fixed length"));

        // ⑦ 短包（<4 块）的 headStable 不能误报「有帧头」
        TtsStat h = new TtsStat();
        h.add(2048, pcm(2048, 0x0100, 1), 2000, t);
        check("1 块不算「有帧头」", !h.headStable());
    }

    // ------------------------------------------------------------ 重采样

    /** 造一段 16bit 交错 PCM：第 i 帧的值 = i * step（便于验算）。 */
    private static byte[] pcmRamp(int frames, int ch, int step) {
        byte[] b = new byte[frames * ch * 2];
        int v = 0;
        for (int i = 0; i < frames; i++) {
            for (int c = 0; c < ch; c++) {
                int off = (i * ch + c) * 2;
                b[off] = (byte) (v & 0xff);
                b[off + 1] = (byte) ((v >> 8) & 0xff);
            }
            v += step;
        }
        return b;
    }

    private static int sampleAt(byte[] b, int frame, int ch, int inCh) {
        int off = (frame * inCh + ch) * 2;
        return (short) (((b[off + 1] & 0xff) << 8) | (b[off] & 0xff));
    }

    /**
     * 播报必须搬成和音乐一样的 48000/双声道，否则混音器要替一条流重采样 ——
     * 那是「开始导航后音乐异常」的怀疑对象之一，必须能验。
     */
    private static void testResample() {
        // ① 格式已一致 → 原样返回（不做拷贝，省得每块都分配）
        byte[] src = pcmRamp(100, 2, 10);
        byte[] same = Resample.convert(src, 48000, 2, 48000, 2);
        check("格式一致时原样返回（不拷贝）", same == src);

        // ② 16k 单声道 → 48k 双声道：长度 ×3 帧 ×2 声道
        byte[] mono = pcmRamp(320, 1, 100);          // 320 帧 = 20ms @16k
        byte[] out = Resample.convert(mono, 16000, 1, 48000, 2);
        int outFrames = out.length / 4;
        check("16k→48k 帧数 ×3（" + outFrames + "）", outFrames == 960);
        check("左右声道内容相同（单→双复制）",
                sampleAt(out, 5, 0, 2) == sampleAt(out, 5, 1, 2));
        check("起始样本不变（" + sampleAt(out, 0, 0, 2) + "）", sampleAt(out, 0, 0, 2) == 0);
        // 第 3 个输出帧对应当于第 1 个输入帧（比率正好 3:1）
        check("3:1 整数倍处值对齐（" + sampleAt(out, 9, 0, 2) + " vs "
                        + sampleAt(mono, 3, 0, 1) + "）",
                Math.abs(sampleAt(out, 9, 0, 2) - sampleAt(mono, 3, 0, 1)) <= 1);

        // ③ 双声道 → 单声道：取平均
        byte[] st = new byte[8];
        // 帧0：L=100, R=300
        st[0] = 100;
        st[2] = 44;
        st[3] = 1;                                   // 300
        byte[] monoOut = Resample.convert(st, 48000, 2, 48000, 1);
        check("双→单取平均（" + sampleAt(monoOut, 0, 0, 1) + " ≈ 200）",
                Math.abs(sampleAt(monoOut, 0, 0, 1) - 200) <= 1);

        // ④ 静音进 = 静音出（别把静音放大成噪声）
        byte[] silence = new byte[1024];
        byte[] sil48 = Resample.convert(silence, 16000, 1, 48000, 2);
        boolean allZero = true;
        for (byte v : sil48) {
            if (v != 0) {
                allZero = false;
                break;
            }
        }
        check("静音重采样后仍是全零", allZero);

        // ⑤ 空输入不炸
        check("空输入返回空", Resample.convert(new byte[0], 16000, 1, 48000, 2).length == 0);
        check("null 输入原样返回", Resample.convert(null, 16000, 1, 48000, 2) == null);

        // ⑥ 44.1k → 48k：帧数按比例
        byte[] r441 = pcmRamp(441, 2, 5);
        byte[] out48 = Resample.convert(r441, 44100, 2, 48000, 2);
        check("44.1k→48k 帧数约 480（" + (out48.length / 4) + "）",
                Math.abs(out48.length / 4 - 480) <= 1);
    }

    // ------------------------------------------------------------ 混合

    /** 造一段固定值的 16bit PCM。 */
    private static byte[] pcmFill(int bytes, int v) {
        byte[] b = new byte[bytes - (bytes % 2)];
        for (int i = 0; i + 1 < b.length; i += 2) {
            b[i] = (byte) (v & 0xff);
            b[i + 1] = (byte) ((v >> 8) & 0xff);
        }
        return b;
    }

    private static int pcmAt(byte[] b, int i) {
        return (short) (((b[i * 2 + 1] & 0xff) << 8) | (b[i * 2] & 0xff));
    }

    /**
     * 混音是「只留一条流」方案的唯一风险点：叠错就会削波、串位或者把音乐改坏。
     */
    /**
     * 主轨不是 48000 时（现场是 44100）播报仍然要**完整、连续**地混进去。
     *
     * 以前每块各自调一次 `Resample.convert`，相位每块归零；现在带小数相位往下一块延续。
     * 这条用例守的是「别再退回逐块重采样」以及「队列不会被越吃越多」。
     */
    /**
     * 起播前先攒够抖动缓冲（`setPrefillMs`）。
     *
     * 对端按 32ms 一块送、混音按需一块块取：队列贴着 0 的时候，对端晚到几毫秒
     * 这一块就取不到，播报里立刻多一段静音 —— 攒两块的余量就能挡掉这件事。
     */
    private static void testNavPrefill() {
        NavMix m = new NavMix();
        m.setPrefillMs(64);                                   // 约两块
        m.push(pcmFill(1536 * 4, 1000));                      // 32ms @48k/2
        byte[] dst = pcmFill(1536 * 4, 10000);
        m.mixInto(dst, 48000, 2);
        check("只到一块时先不开口（攒抖动缓冲）", m.mixed() == 0);
        check("音乐一个字节都不动（" + pcmAt(dst, 100) + "）", pcmAt(dst, 100) == 10000);

        m.push(pcmFill(1536 * 4, 1000));                      // 再来一块，共 64ms
        byte[] dst2 = pcmFill(1536 * 4, 10000);
        m.mixInto(dst2, 48000, 2);
        check("攒够之后开口（mixed " + m.mixed() + "）", m.mixed() > 0);
    }

    private static void testNavMix44100() {
        NavMix m = new NavMix();
        int inFrames = 1536;                 // 32ms @ 48000
        int outFrames = 1411;                // 32ms @ 44100
        int mixedBlocks = 0;
        for (int b = 0; b < 10; b++) {
            byte[] in = new byte[inFrames * 4];
            for (int i = 0; i < inFrames; i++) {
                int idx = b * inFrames + i;
                int v = (int) Math.round(Math.sin(2 * Math.PI * 300 * idx / 48000.0) * 20000);
                int off = i * 4;
                in[off] = (byte) (v & 0xff);
                in[off + 1] = (byte) ((v >> 8) & 0xff);
                in[off + 2] = in[off];
                in[off + 3] = in[off + 1];
            }
            m.push(in);
            byte[] dst = new byte[outFrames * 4];
            if (m.mixInto(dst, 44100, 2) > 0) {
                mixedBlocks++;
            }
        }
        check("44.1k 主轨：每一块播报都混进去了（" + mixedBlocks + "/10）", mixedBlocks >= 9);
        check("44.1k 主轨：队列没有被越吃越多（剩 " + m.pending() + "B）", m.pending() < 8192);
    }

    /**
     * 有状态的流式重采样：**分块与一次性必须等价**。
     *
     * 播报每 32ms 来一块 16k 单声道，主轨是 48k 双声道。以前每块各自 convert，
     * 等于每秒把时间轴掰正 31 次 —— 现场听感是「音质比手机自己混的差很多」。
     */
    private static void testResampleStream() {
        int inFrames = 512;                    // 16k 下 32ms
        int blocks = 10;
        int n = inFrames * blocks;
        // 1kHz 正弦（16k 采样）
        byte[] all = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            int v = (int) Math.round(Math.sin(2 * Math.PI * 1000 * i / 16000.0) * 12000);
            all[i * 2] = (byte) (v & 0xff);
            all[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        // 分块
        Resample.Stream chunked = new Resample.Stream(16000, 1, 48000, 2);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        for (int b = 0; b < blocks; b++) {
            byte[] part = new byte[inFrames * 2];
            System.arraycopy(all, b * inFrames * 2, part, 0, part.length);
            byte[] out = chunked.convert(part);
            if (out != null) {
                bo.write(out, 0, out.length);
            }
        }
        byte[] a = bo.toByteArray();
        // 一次性
        byte[] b1 = new Resample.Stream(16000, 1, 48000, 2).convert(all);
        if (b1 == null) {
            b1 = new byte[0];
        }
        int fa = a.length / 4;
        int fb = b1.length / 4;
        check("分块转换的帧数与一次性一致（" + fa + " vs " + fb + "）", Math.abs(fa - fb) <= 4);
        check("16k→48k 是 3 倍（" + fa + " 帧，应为 " + (n * 3) + "）", Math.abs(fa - n * 3) <= 8);
        // 波形对得上（取中段若干点比较）
        int maxDiff = 0;
        for (int i = 500; i < Math.min(fa, fb) - 500; i += 37) {
            int x = pcmAt(a, i);
            int y = pcmAt(b1, i);
            maxDiff = Math.max(maxDiff, Math.abs(x - y));
        }
        check("分块与一次性的波形一致（最大差 " + maxDiff + "）", maxDiff <= 2);
        // 连续：相邻样本跳变不超过正弦本身的斜率太多
        int maxJump = 0;
        for (int i = 1; i < fa; i++) {
            maxJump = Math.max(maxJump, Math.abs(pcmAt(a, i) - pcmAt(a, i - 1)));
        }
        // 1kHz @48k 幅度 12000：每样本斜约 1570
        check("跨块连续，没有台阶（最大跳变 " + maxJump + " < 2600）", maxJump < 2600);
    }

    private static void testNavMix() {
        // ① 48k/2 等长：能混、队列能清、计数对
        NavMix m = new NavMix();
        m.push(pcmFill(8, 1000));
        check("入队后 pending 正确（8）", m.pending() == 8);
        byte[] media = pcmFill(8, 200);
        int n = m.mixInto(media, 48000, 2);
        check("48k/2 等长叠加：混入字节数 = 8", n == 8);
        // 有 6ms 淡入：第一帧的增益还接近 0，所以「音乐 200 + 播报 1000」
        // 不会一上来就变成 1200（那一跳就是「咔」的来源）。
        check("淡入：第一帧几乎不动音乐（" + pcmAt(media, 0) + "）",
                pcmAt(media, 0) >= 200 && pcmAt(media, 0) <= 215);
        check("混完队列空", m.pending() == 0);
        check("mixed 统计累加", m.mixed() == 8);

        // ② 饱和：不许溢出回绕（回绕会「啪」一声）
        NavMix sat = new NavMix();
        sat.push(pcmFill(4000, 30000));
        byte[] loud = pcmFill(4000, 30000);
        sat.mixInto(loud, 48000, 2);
        int maxLoud = 0;
        for (int i = 0; i < 2000; i++) {
            maxLoud = Math.max(maxLoud, Math.abs(pcmAt(loud, i)));
        }
        check("满幅叠加不越界（峰值 " + maxLoud + "）", maxLoud <= 32767);
        check("满幅叠加不回绕（峰值必须为正且 > 20000）", maxLoud > 20000);

        // ③ 没有播报时，主轨必须原样（一个字节都不许动）
        NavMix empty = new NavMix();
        byte[] keep = pcmFill(16, 777);
        int r = empty.mixInto(keep, 48000, 2);
        check("播报为空 → 返回 0", r == 0);
        check("播报为空 → 音乐原样", pcmAt(keep, 0) == 777 && pcmAt(keep, 7) == 777);

        // ④ 播报比这块短：只叠前面的部分，剩下的音乐不动
        NavMix part = new NavMix();
        part.push(pcmFill(4, 500));
        byte[] half = pcmFill(16, 100);
        part.mixInto(half, 48000, 2);
        check("前半混入且仍是正向（" + pcmAt(half, 0) + "）",
                pcmAt(half, 0) >= 100 && pcmAt(half, 0) <= 120);
        check("后半保持音乐（" + pcmAt(half, 7) + "）", pcmAt(half, 7) == 100);

        // ⑤ 主轨不是 48k/2 时：按「时长」取量并重采样，不能按字节硬取
        NavMix other = new NavMix();
        other.push(pcmFill(192 * 100, 300));            // 100ms 的 48k/2
        byte[] m441 = pcmFill(44100 * 2 * 2 / 10, 0);    // 100ms 的 44.1k/2
        other.mixInto(m441, 44100, 2);
        check("44.1k 主轨也按 100ms 取量（剩余应接近 0，实际 "
                + other.pending() + "）", other.pending() < 192 * 10);

        // ⑥ 超容量丢最旧的（积压太久只会让播报延迟）
        NavMix cap = new NavMix();
        byte[] big = pcmFill(100 * 1024, 1);
        for (int i = 0; i < 20; i++) {
            cap.push(big);
        }
        // 上限抬到 1200ms：主轨换格式/重建那一下混音会停一秒左右，400ms 会把整段播报切掉
        check("积压不超过 1200ms 上限（" + cap.pending() + "B）", cap.pending() <= 230400);
        check("丢掉的字节被记账（" + cap.dropped() + "B）", cap.dropped() > 0);

        // ⑦ clear
        NavMix cl = new NavMix();
        cl.push(pcmFill(64, 5));
        cl.clear();
        check("clear 后队列空", cl.pending() == 0);

        // ⑧ 非法主轨格式：不混、不炸
        NavMix bad = new NavMix();
        bad.push(pcmFill(8, 100));
        check("声道数非法时不混", bad.mixInto(pcmFill(8, 0), 48000, 3) == 0);
        check("非法格式时数据仍在队列里（不丢）", bad.pending() == 8);
    }

    /**
     * 「破音、杂声」专门回归：混音这一环再也不许把波形做坏。
     *
     * <p>三条不变量：<b>不削顶</b>（软限幅）、<b>静音播报不压音乐</b>
     * （否则音乐每句话之间忽大忽小）、<b>播报结束音乐平滑回满</b>（否则 10dB 台阶 = 「咚」）。
     */
    private static void testNavNoBreak() {
        // ① 静音播报块：主轨必须一个字节都不动（对端在两句之间也会送定长的加密静音块）
        NavMix quiet = new NavMix();
        quiet.push(pcmFill(4000, 0));
        byte[] keep = pcmFill(4000, 8000);
        int r = quiet.mixInto(keep, 48000, 2);
        check("静音播报块 → 不混（返回 0）", r == 0);
        check("静音播报块 → 音乐原样（" + pcmAt(keep, 0) + "）", pcmAt(keep, 0) == 8000);

        // ② 满幅播报 + 满幅音乐：软限幅后不进负数（硬钳位回绕就会突变符号）
        NavMix hot = new NavMix();
        hot.push(pcmFill(20000, 32767));
        byte[] mixer = pcmFill(20000, 32767);
        hot.mixInto(mixer, 48000, 2);
        int min = 32767;
        for (int i = 0; i < 5000; i++) {
            min = Math.min(min, pcmAt(mixer, i));
        }
        check("满幅叠加后没有回绕（最小样本 " + min + "）", min > 0);
        check("软限幅真的动作了（" + hot.clipped() + " 样本）", hot.clipped() > 0);

        // ③ 正常电平不该被限幅动过
        NavMix normal = new NavMix();
        normal.push(pcmFill(4000, 2000));
        normal.mixInto(pcmFill(4000, 3000), 48000, 2);
        check("正常电平不触发限幅（" + normal.clipped() + "）", normal.clipped() == 0);

        // ④ 播报结束 → 音乐平滑回到原值（release 按 RELEASE_MS 把 duck 收回去）
        NavMix rel = new NavMix();
        // 播报用很小的电平（300，刚好过 audible 阈值）：这样输出≈「音乐×0.3 + 270」，
        // 才能用数值直接判断「音乐是不是真的被压低了」，而不被播报本身的幅度搅乱。
        rel.push(pcmFill(8000, 300));                  // 2000 帧 = 41ms
        byte[] playing = pcmFill(8000, 10000);
        rel.mixInto(playing, 48000, 2);
        int ducked = pcmAt(playing, 1500);             // 稳态（淡入已完成）
        check("播报期间音乐被压低（" + ducked + " 应≈3000）", ducked < 4000);
        // ★ 队列空了 400ms：还不够 HOLD(600ms)，**必须继续让路**。
        //   这一条正是「播报一顿一顿」的老病根：以前只要队列一空就 release()，
        //   下一块到了再花 6ms 淡回来 —— 播报期间音频幅度每几十毫秒起伏一次。
        byte[] hold = pcmFill(48000 * 4 * 4 / 10, 10000);       // 400ms
        rel.mixInto(hold, 48000, 2);
        int held = pcmAt(hold, 18000);
        check("短暂没数据时保持让路、不抽一下（" + held + " 应≈3000）", held < 4000);

        // 再放 400ms（累计 800ms > HOLD）：这时才开始渐进放开
        byte[] after = pcmFill(48000 * 4 * 4 / 10, 10000);
        rel.mixInto(after, 48000, 2);
        int midRelease = pcmAt(after, 2000);
        check("超过 HOLD 之后才是渐进的（" + midRelease + "）",
                midRelease > ducked && midRelease < 10000);
        // 继续放 1s，必须完全回到满幅
        for (int k = 0; k < 10; k++) {
            rel.mixInto(pcmFill(48000 * 4 / 10, 10000), 48000, 2);
        }
        byte[] finalBuf = pcmFill(4800, 10000);
        rel.mixInto(finalBuf, 48000, 2);
        check("最终回到满幅（" + pcmAt(finalBuf, 20) + "）", pcmAt(finalBuf, 20) == 10000);

        // ⑤ 取量必须帧对齐：主轨 44.1k 时也不能取走奇数字节（否则后续样本高低字节互换 = 噪声）
        NavMix align = new NavMix();
        align.push(pcmFill(40000, 500));
        for (int k = 0; k < 10; k++) {
            align.mixInto(pcmFill(3528, 0), 44100, 2);   // 20ms 的 44.1k/2
        }
        check("44.1k 主轨：混入字节数按 4 对齐（" + align.mixed() + "）", align.mixed() % 4 == 0);

        // ⑥ 淡入不能让播报「消失」：连续喂 3 块之后，播报应该已经进到满增益
        NavMix ramp = new NavMix();
        ramp.push(pcmFill(4 * 288, 10000));            // 正好 6ms 的播报
        byte[] first = pcmFill(4 * 288, 0);
        ramp.mixInto(first, 48000, 2);
        check("淡入完成后播报达到约 0.9 增益（" + pcmAt(first, 574) + "）",
                pcmAt(first, 574) > 8000);
        check("淡入起点几乎无声（" + pcmAt(first, 0) + "）", Math.abs(pcmAt(first, 0)) < 500);
    }

    /**
     * 「播报时音乐断断续续」专门回归。
     *
     * <p>日志 `播报体检 静音 47%`：导航语音有近一半的块是静音。若遇到静音块就不混，
     * 而「不混」= 音乐原样满音量写出去。于是音乐在 0.30 ↔ 1.00 之间每 32ms 跳一次。
     *
     * <p>不变量：<b>播报一旦开始，音乐就一直让路；只有连续静音超过 HOLD 才放回来。</b>
     */
    private static void testNavHold() {
        final int fr = 1536;                        // 32ms @48k，和对端一块 PCM 一样长
        final int bytes = fr * 4;                   // 48k/双声道/16bit
        NavMix h = new NavMix();

        // ① 播报开始：音乐让路
        // 播报电平取 300（刚好越过 audible 阈值）：输出≈音乐×0.3 + 270，
        // 数值上就能看出音乐到底有没有让路，不被播报自己的幅度带偏。
        h.push(pcmFill(bytes, 300));
        byte[] b1 = pcmFill(bytes, 10000);
        h.mixInto(b1, 48000, 2);
        int ducked = pcmAt(b1, bytes / 2 - 2);
        check("播报开始后音乐让路（" + ducked + " 应≈3270）", ducked < 4000);

        // ② 播报里的静音块：不混播报，但绝不能把音乐抬回满幅
        int maxDuringSilence = 0;
        for (int i = 0; i < 15; i++) {              // 15 × 32ms = 480ms < HOLD
            h.push(pcmFill(bytes, 0));
            byte[] b = pcmFill(bytes, 10000);
            int r = h.mixInto(b, 48000, 2);
            if (i == 0) {
                check("静音块不往主轨加播报（返回 0）", r == 0);
            }
            maxDuringSilence = Math.max(maxDuringSilence, pcmAt(b, 200));
        }
        check("静音块期间音乐保持让路（最大 " + maxDuringSilence + "）", maxDuringSilence < 4000);

        // ③ 连续静音超过 HOLD：音乐被放回来（而且是一步一步回，不是跳）
        boolean restored = false;
        int steps = 0;
        for (int i = 0; i < 80 && !restored; i++) {
            h.push(pcmFill(bytes, 0));
            byte[] b = pcmFill(bytes, 10000);
            h.mixInto(b, 48000, 2);
            int v = pcmAt(b, bytes / 2 - 2);
            if (v > 4000) {
                steps++;
            }
            if (v >= 9990) {
                restored = true;
            }
        }
        check("连续静音超过 HOLD 后音乐回到满幅", restored);
        check("恢复过程有好几块，不是一步跳（" + steps + " 块）", steps >= 2);

        // ④ 播报数据「取完就空」不代表说完：还在说话时必须一直让路
        NavMix keep = new NavMix();
        keep.push(pcmFill(bytes, 8000));            // 只有一块，取完就空
        keep.mixInto(pcmFill(bytes, 10000), 48000, 2);
        // 下一块 music 没有播报数据可混（队列已被取空）—— 这时若按「空 = 说完了」处理，
        // 音乐会在下一块直接跳回满幅，那正是第一次尝试就踩到的颤音。
        byte[] next = pcmFill(bytes, 10000);
        keep.mixInto(next, 48000, 2);
        check("一块播报后的下一块不许突然满幅（" + pcmAt(next, 100) + "）",
                pcmAt(next, 100) < 4000);
    }

    private static void testWatchGate() {
        // 三种「不出画」根本不是一回事，判据必须分开 —— 全当成黑屏处理就会误判
        check("有帧上屏 → RENDERED",
                WatchGate.decide(1, 0, 0, 0) == WatchGate.Verdict.RENDERED);
        check("VIDEO 一个块都没来 → WAIT_MORE（不换引擎）",
                WatchGate.decide(0, 0, 0, 0) == WatchGate.Verdict.WAIT_MORE);
        check("块来了但没有 IDR → WAIT_MORE（硬解只认 IDR 起步，换引擎也没用）",
                WatchGate.decide(0, 455, 0, 3) == WatchGate.Verdict.WAIT_MORE);
        check("有流、有 IDR、就是不出画 → ESCALATE（这才是真黑屏）",
                WatchGate.decide(0, 455, 1606678406L, 0) == WatchGate.Verdict.ESCALATE);
        check("流在跑的时候推迟计数不影响结论",
                WatchGate.decide(0, 455, 1606678406L, WatchGate.DEFER_MAX) == WatchGate.Verdict.ESCALATE);
        check("推迟到上限前的最后一轮仍然 WAIT_MORE",
                WatchGate.decide(0, 0, 0, WatchGate.DEFER_MAX - 1) == WatchGate.Verdict.WAIT_MORE);
        check("推迟 " + WatchGate.DEFER_MAX + " 次还是没流 → GIVE_UP（别再判了）",
                WatchGate.decide(0, 0, 0, WatchGate.DEFER_MAX) == WatchGate.Verdict.GIVE_UP);
        check("出画优先于所有门禁",
                WatchGate.decide(3, 0, 0, WatchGate.DEFER_MAX) == WatchGate.Verdict.RENDERED);

        check("why：没字节 → 「一字节没来」", WatchGate.why(0, 0).contains("not sent a single byte"));
        check("why：没有 IDR → 点名 IDR", WatchGate.why(10, 0).contains("no IDR"));
        check("why：流在跑 → 「一帧都没上屏」", WatchGate.why(10, 1234L).contains("nothing was rendered"));
    }

    private static void testFrameStall() {
        // ① 通道只是安静：一帧都没开始读，超时必须原样抛出 SocketTimeoutException（调用方继续等）
        java.io.InputStream idle = new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.net.SocketTimeoutException("idle");
            }
        };
        try {
            CarlifeFrame.read(idle, CarlifeChannel.CMD);
            check("空闲超时应当抛出异常", false);
        } catch (java.net.SocketTimeoutException e) {
            check("空闲超时原样抛出 SocketTimeoutException（这条通道只是没人说话）", true);
        } catch (java.io.IOException e) {
            check("空闲超时不该被当成帧残缺（got " + e + "）", false);
        }

        // ② 从帧头开始就没下文：同样原样抛出（帧还没开始，不能算错位）
        java.io.InputStream headStall = new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.net.SocketTimeoutException("idle");
            }
        };
        try {
            CarlifeFrame.read(headStall, CarlifeChannel.VIDEO);
            check("帧头没来也必须抛异常", false);
        } catch (java.net.SocketTimeoutException e) {
            check("帧头没来 → SocketTimeoutException（不是残缺）", true);
        } catch (java.io.IOException e) {
            check("帧头没来不该判残缺（got " + e + "）", false);
        }

        // ③ 读到半个帧就没下文：必须是 StalledException —— 这条通道再读下去只会永远卡住
        final int[] calls = {0};
        java.io.InputStream partial = new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
                if (calls[0]++ == 0) {
                    return 0x00;                 // 帧头的第一个字节，之后永远没有下文
                }
                throw new java.net.SocketTimeoutException("stall");
            }

            @Override
            public int read(byte[] b, int off, int len) throws java.io.IOException {
                throw new java.net.SocketTimeoutException("stall");
            }
        };
        long old = CarlifeFrame.stallMs;
        CarlifeFrame.stallMs = 60;               // 自测里别真等 20 秒
        try {
            CarlifeFrame.read(partial, CarlifeChannel.CMD);
            check("半个帧应当抛出 StalledException", false);
        } catch (CarlifeFrame.StalledException e) {
            check("半个帧 → StalledException（通道假活的唯一证据）", true);
            check("异常里带上「收到几 / 共几」", e.getMessage().contains("/"));
        } catch (java.io.IOException e) {
            check("半个帧不该被当成普通 IO 异常（got " + e + "）", false);
        } finally {
            CarlifeFrame.stallMs = old;
        }
    }

    private static void testPrependParams() {
        byte[] sps = raw(7, 6);
        byte[] pps = raw(8, 3);
        check("sps 是裸 NAL（不带起始码）len=" + sps.length, (sps[0] & 0x1f) == 7 && sps.length == 7);

        // 1. 裸 IDR：必须补成 7,8,5
        byte[] bare = sliceNal(5, 0, 8);
        byte[] fixed = AvcStream.prependParams(bare, sps, pps);
        check("裸 IDR 补成了 7,8,5（got " + AvcStream.nalTypes(fixed) + "）",
                AvcStream.nalTypes(fixed).startsWith("7,8,5"));
        check("补完还是 1 张图（got " + AvcStream.nalTypes(fixed) + "）",
                AvcStream.nalTypes(fixed).contains("/ 1 picture"));
        check("补完长度变长 " + (fixed.length - bare.length) + "B",
                fixed.length == bare.length + sps.length + 4 + pps.length + 4);
        check("起始码正确 00 00 00 01 67",
                fixed[0] == 0 && fixed[1] == 0 && fixed[2] == 0 && fixed[3] == 1
                        && (fixed[4] & 0x1f) == 7);
        check("补完仍然「以关键帧开头」", AvcStream.startsWithIdr(fixed));

        // 2. 已经自带参数集：不许重复塞
        byte[] withParams = cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8));
        check("自带参数集的不动（同一对象）",
                AvcStream.prependParams(withParams, sps, pps) == withParams);
        check("自带参数集的不变长",
                AvcStream.prependParams(withParams, sps, pps).length == withParams.length);

        // 3. 参数集还没解析出来：原样返回，别造出半截 AU
        check("sps/pps 为 null 时原样返回",
                AvcStream.prependParams(bare, null, null) == bare);

        // 4. 缺一半参数集：整对补在最前面，顺序必须是 SPS→PPS
        byte[] spsOnly = cat(nal(7, 6), sliceNal(5, 0, 8));
        byte[] fixPps = AvcStream.prependParams(spsOnly, sps, pps);
        check("缺 PPS 时整对补上且顺序正确（got " + AvcStream.nalTypes(fixPps) + "）",
                AvcStream.nalTypes(fixPps).startsWith("7,8,7,5"));

        // 5. keyWithParams：缓存的关键帧即使当初没带参数集，取出来也要带
        AvcStream s2 = new AvcStream((au, ts, n) -> {
        });
        s2.feed(cat(nal(7, 6), nal(8, 3), sliceNal(5, 0, 8)), 1L);
        s2.feed(sliceNal(5, 0, 8), 1L);
        byte[] k = s2.keyWithParams();
        check("keyWithParams 带参数集（got " + AvcStream.nalTypes(k) + "）",
                k != null && AvcStream.nalTypes(k).startsWith("7,8,5"));

        // 6. P 帧永远不该被当成叫醒用的关键帧
        check("P 图不满足 startsWithIdr", !AvcStream.startsWithIdr(sliceNal(1, 0, 8)));
    }

    private static byte[] nal(int type, int bodyLen) {
        byte[] out = new byte[4 + 1 + bodyLen];
        out[3] = 1;
        out[4] = (byte) type;
        for (int i = 0; i < bodyLen; i++) {
            out[5 + i] = (byte) (0x30 + i);
        }
        return out;
    }

    /** 造一个 slice NAL：first_mb_in_slice 用指数哥伦布编码，后面补 padLen 字节。 */
    private static byte[] sliceNal(int type, int firstMb, int padLen) {
        StringBuilder sb = new StringBuilder();
        int code = firstMb + 1;
        int nb = 31 - Integer.numberOfLeadingZeros(code);
        for (int i = 0; i < nb; i++) {
            sb.append('0');
        }
        for (int i = nb; i >= 0; i--) {
            sb.append(((code >> i) & 1) == 1 ? '1' : '0');
        }
        while (sb.length() % 8 != 0) {
            sb.append('0');
        }
        int body = sb.length() / 8 + padLen;
        byte[] out = new byte[4 + 1 + body];
        out[3] = 1;
        out[4] = (byte) type;
        for (int i = 0; i < body; i++) {
            int v = 0;
            for (int j = 0; j < 8; j++) {
                int idx = i * 8 + j;
                v = (v << 1) | (idx < sb.length() && sb.charAt(idx) == '1' ? 1 : 0);
            }
            out[5 + i] = (byte) v;
        }
        return out;
    }

    /** 造一个能解析出 w×h 的 SPS（含 NAL 头，不含起始码）。 */
    private static byte[] sps(int profile, int w, int h, boolean high) {
        int mbsW = (w + 15) / 16;
        int mbH = (h + 15) / 16;
        int cropR = (mbsW * 16 - w) / 2;
        int cropB = (mbH * 16 - h) / 2;
        StringBuilder sb = new StringBuilder();
        putBits(sb, 8, profile);
        putBits(sb, 8, 0);
        putBits(sb, 8, 30);
        putUe(sb, 0);
        if (high) {
            putUe(sb, 1);
            putUe(sb, 0);
            putUe(sb, 0);
            putBits(sb, 1, 0);
            putBits(sb, 1, 0);
        }
        putUe(sb, 0);
        putUe(sb, 2);
        putUe(sb, 1);
        putBits(sb, 1, 0);
        putUe(sb, mbsW - 1);
        putUe(sb, mbH - 1);
        putBits(sb, 1, 1);
        putBits(sb, 1, 1);
        boolean crop = cropR > 0 || cropB > 0;
        putBits(sb, 1, crop ? 1 : 0);
        if (crop) {
            putUe(sb, 0);
            putUe(sb, cropR);
            putUe(sb, 0);
            putUe(sb, cropB);
        }
        sb.append('1');
        while (sb.length() % 8 != 0) {
            sb.append('0');
        }
        byte[] rbsp = new byte[sb.length() / 8];
        for (int i = 0; i < rbsp.length; i++) {
            int v = 0;
            for (int j = 0; j < 8; j++) {
                v = (v << 1) | (sb.charAt(i * 8 + j) == '1' ? 1 : 0);
            }
            rbsp[i] = (byte) v;
        }
        byte[] escaped = escape(rbsp);
        byte[] out = new byte[escaped.length + 1];
        out[0] = 0x67;
        System.arraycopy(escaped, 0, out, 1, escaped.length);
        return out;
    }

    private static void putBits(StringBuilder sb, int n, int v) {
        for (int i = n - 1; i >= 0; i--) {
            sb.append(((v >> i) & 1) == 1 ? '1' : '0');
        }
    }

    private static void putUe(StringBuilder sb, int v) {
        int code = v + 1;
        int nb = 31 - Integer.numberOfLeadingZeros(code);
        for (int i = 0; i < nb; i++) {
            sb.append('0');
        }
        putBits(sb, nb + 1, code);
    }

    private static byte[] escape(byte[] rbsp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int zeros = 0;
        for (byte x : rbsp) {
            int v = x & 0xff;
            if (zeros >= 2 && v <= 3) {
                out.write(3);
                zeros = 0;
            }
            out.write(v);
            zeros = v == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static String hex(byte[] b) {
        return hex(b, 0, b.length);
    }

    private static String hex(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < off + len && i < b.length; i++) {
            sb.append(String.format("%02x", b[i] & 0xff));
        }
        return sb.toString();
    }

    /**
     * media3 1.5.1 的 {@link LoadControl} 里，default 实现不是「兜底值」，而是
     * <b>直接抛 IllegalStateException</b>（{@code getBackBufferDurationUs not implemented}）。
     *
     * <p>于是「少实现一个重载」这种错误，javac 查不出来、d8 查不出来，
     * 只会在真机上 {@code new ExoPlayer.Builder().build()} 那一行炸掉 —— 1.5-0101 就是这么翻车的。
     * 这里把「接口声明的每一个方法都必须由 {@link LiveLoadControl} 自己实现」钉成断言，
     * 以后换 media3 版本、接口新增方法，这条会第一个红。
     */
    private static void testLoadControlCoverage() {
        List<String> missing = new ArrayList<>();
        int total = 0;
        for (Method m : LoadControl.class.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                continue;
            }
            // 判据不是「我们有没有实现」，而是「解析到最后落在谁身上」。
            // 只要某个方法解析到 LoadControl 自己，那就是接口的 default ——
            // 而这个接口的 default 几乎全是 throw IllegalStateException("xxx not implemented")。
            //
            // 上一版这里漏掉了 void 方法，理由是「生命周期钩子应该是空实现」，
            // 结果 1.11.1 的 onTracksSelected（4 个重载，void）在出画瞬间抛异常：
            //   IllegalStateException: onTracksSelected not implemented
            //   at ExoPlayerImplInternal.updateLoadControlTrackSelection
            // 所以现在不分有值/无值，一律要求「不是接口 default」。
            total++;
            try {
                Method impl = LiveLoadControl.class.getMethod(m.getName(), m.getParameterTypes());
                if (impl.getDeclaringClass().equals(LoadControl.class)) {
                    missing.add(m.getName() + "(落到会抛异常的 default)");
                }
            } catch (NoSuchMethodException e) {
                missing.add(m.getName() + "(未实现)");
            }
        }
        check("LoadControl 的 " + total + " 个方法没有一个落到会抛异常的 default 上"
                + (missing.isEmpty() ? "" : " → 漏：" + missing), missing.isEmpty());

        LiveLoadControl lc = new LiveLoadControl(300, 0);
        check("回溯缓冲恒为 0（否则过期样本会一直堆在队列里）", lc.getBackBufferDurationUs() == 0);
        check("起播门槛 0：有 1us 数据就开播", lc.shouldStartPlayback(1, 1f, false, C.TIME_UNSET));
        check("缓冲超上限就不再要数据", !lc.shouldContinueLoading(0, C.msToUs(400), 1f));
        check("缓冲没到上限就继续要", lc.shouldContinueLoading(0, C.msToUs(100), 1f));
    }

    // ------------------------------------------------------------ PTS 时间轴

    private static void testPtsFirstFrame() {
        PtsClock c = new PtsClock();
        check("第一帧 PTS 归零（staging 攒帧不会变成起播先黑几帧）", c.ptsUs(1000, 1000) == 0);
    }

    /**
     * 画面在动的时候必须「按到达间隔走」：30fps 就是 33ms 一帧。
     *
     * <p>如果所有间距都被压成 8ms，画面会比实时跑得快，队列被抽干、反复停顿；
     * 只有超大间距（= 中间停过）才该压。
     */
    private static void testPtsSteady() {
        PtsClock c = new PtsClock();
        long start = 5000;
        long p0 = c.ptsUs(start, start);
        long p1 = c.ptsUs(start + 33, start);
        long p2 = c.ptsUs(start + 66, start);
        check("30fps 时 PTS 间距 = 33ms（不压缩，保持实时节奏）",
                p0 == 0 && p1 == 33_000 && p2 == 66_000);
    }

    /**
     * 这一条就是「划一下等一秒」的回归测试。
     *
     * <p>画面静止 1.3 秒（对端不发帧）→ ExoPlayer 进 BUFFERING → 播放位置冻结；
     * 若新帧的 PTS 仍是「墙钟 - 起点」= 1.3s，渲染器就要等满 1.3 秒，而且这个偏移
     * 永久存在。抹平之后新帧紧接上一帧（{@link PtsClock#RESUME_STEP_US}），立刻出画。
     */
    private static void testPtsStallCut() {
        PtsClock c = new PtsClock();
        long start = 0;
        c.ptsUs(start, start);
        long last = c.ptsUs(start + 33, start);
        long afterStall = c.ptsUs(start + 1333, start);       // 停了 1.3 秒
        check("停 1.3s 后新帧只比上一帧晚 " + (PtsClock.RESUME_STEP_US / 1000) + "ms（不等待）",
                afterStall - last == PtsClock.RESUME_STEP_US);
        check("累计抹平量 = 停顿时长 - 提前量（约 1292ms）",
                Math.abs(c.cutMs() - 1292) <= 2);
        long next = c.ptsUs(start + 1366, start);
        check("抹平之后继续按 33ms 走（不会二次漂移）",
                next - afterStall == 33_000);
    }

    private static void testPtsMonotonic() {
        PtsClock c = new PtsClock();
        long start = 0;
        long prev = c.ptsUs(start, start);
        boolean mono = true;
        for (int i = 0; i < 200; i++) {
            // 同一毫秒来好几帧，也要严格单调（SampleQueue 视相等为同一帧）
            long p = c.ptsUs(start + (i / 3), start);
            if (p <= prev) {
                mono = false;
            }
            prev = p;
        }
        check("同一毫秒来多帧时 PTS 仍严格单调", mono);
        check("PTS 永不为负", prev >= 0);
    }

    // ------------------------------------------------------------ 速度追赶

    /**
     * 没超的时候就该闭嘴：正常抖动不能动播放速度。
     *
     * <p>每次改速度都会让 media3 重算 codec 的 operating rate，抖来抖去比慢几十毫秒更难受。
     */
    private static void testSpeedIdle() {
        SpeedTrim s = new SpeedTrim();
        check("超出量很小 → 1.00x（不追）", s.update(20) == 1f);
        check("不追的时候 trimming() 为 false", !s.trimming());
        check("从没追过时 trims()=0", s.trims() == 0);
    }

    /**
     * 超出量大的时候必须真的追，且速度随超出量上升 —— 但只到上限。
     *
     * <p>1.20x 是有意的天花板：再快眼睛就能看出「快进」，而车联最怕画面看着不对劲。
     */
    private static void testSpeedCatchUp() {
        SpeedTrim s = new SpeedTrim();
        float slow = s.update(SpeedTrim.DEADBAND_MS + 20);      // 稍微超一点
        check("超出死区 → 开始追（> 1.0x）", slow > 1.001f);
        check("追的时候 trimming() 为 true", s.trimming());

        SpeedTrim s2 = new SpeedTrim();
        float fast = s2.update(400);                            // 超很多
        check("超出越多，追得越快", fast > slow);
        s2 = null;
    }

    /**
     * 滞回：落在「已经追了一点、但又不算明显超」的区间时，速度必须原地不动。
     *
     * <p>否则 over 在 70ms 上下抖一下，速度就会在 1.00 和 1.20 之间反复跳 ——
     * 每次都动 codec 参数，画面会一顿一顿的。
     */
    private static void testSpeedHysteresis() {
        SpeedTrim s = new SpeedTrim();
        s.update(300);                                          // 先追起来
        float at = s.speed();
        check("追起来之后速度 > 1", at > 1.001f);
        float again = s.update(SpeedTrim.DEADBAND_MS / 2);      // 落进死区（35ms）
        check("落进死区速度保持不变（不来回跳）", again == at);
        float drop = s.update(SpeedTrim.STOP_MS);               // 落回停止线以下
        check("回到停止线以内 → 立刻恢复 1.00x", drop == 1f);
        check("恢复后 trimming() 变回 false", !s.trimming());
    }

    /** 上限与下限：速度永远在 [1.0, MAX_SPEED]，永远不会慢放。 */
    private static void testSpeedCaps() {
        SpeedTrim s = new SpeedTrim();
        float max = 0;
        for (int over = 0; over <= 3000; over += 50) {
            float v = s.update(over);
            if (v > max) {
                max = v;
            }
            if (v < 1f) {
                check("速度永远不小于 1.0（绝不慢放，慢放等于加延迟）", false);
                return;
            }
        }
        check("速度不超过上限 " + SpeedTrim.MAX_SPEED + "x（再快就看得出快进）",
                max <= SpeedTrim.MAX_SPEED + 1e-6);
        check("超出量极大时确实追到上限", Math.abs(max - SpeedTrim.MAX_SPEED) < 0.02f);
    }

    /**
     * 收敛性：积压被吃掉之后必须自己松油门 —— 否则会一直 1.2x 快放下去，
     * 画面越来越超前，最后撞到「过期帧」被丢。
     */
    private static void testSpeedSettles() {
        SpeedTrim s = new SpeedTrim();
        float running = s.update(250);
        check("有积压时在追", running > 1.001f);
        int steps = 0;
        // 模拟闭环：每秒积压按速度差衰减，直到落回停止线以内
        long over = 250;
        while (over > 0 && steps < 40) {
            float v = s.update(over);
            over -= Math.max(1, (long) ((v - 1f) * 1000));
            if (over < 0) {
                over = 0;
            }
            steps++;
        }
        check("积压能在有限步内被吃掉（不会永远追不上）", over <= SpeedTrim.STOP_MS);
        check("吃掉积压后速度回到 1.00x", s.update(over) == 1f || s.update(0) == 1f);
    }

    // ------------------------------------------------------------ [13] PCM 体检

    /** 全 0 就是「对端发的是静音」—— 这时再怎么调播放器都没用。 */
    private static void testPcmSilence() {
        byte[] zero = new byte[4096];
        PcmProbe.Stats s = PcmProbe.scan(zero, zero.length);
        check("全 0 的块：零值占比 = 1", s.zeroRatio() == 1.0);
        check("全 0 的块：峰值 = 0、rms = 0", s.peak == 0 && s.rms == 0);
        check("全 0 的块判成「全静音」", s.verdict().contains("all silent"));
        check("全 0 的块不算有声", !s.audible());
    }

    /** 正弦是「真音频」的代表：rms = 幅度/√2，峰值 = 幅度。 */
    private static void testPcmSine() {
        int samples = 2048;
        byte[] pcm = new byte[samples * 2];
        double amp = 8000;
        for (int i = 0; i < samples; i++) {
            int v = (int) Math.round(amp * Math.sin(2 * Math.PI * 1000 * i / 44100.0));
            pcm[i * 2] = (byte) (v & 0xff);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        PcmProbe.Stats s = PcmProbe.scan(pcm, pcm.length);
        check("正弦：峰值≈幅度（" + s.peak + " vs 8000）", Math.abs(s.peak - 8000) <= 1);
        check("正弦：rms≈幅度/√2（" + Math.round(s.rms) + " vs 5657）",
                Math.abs(s.rms - 5657) <= 240);
        check("正弦判成「正常」", "normal".equals(s.verdict()));
        check("正弦算有声", s.audible());
    }

    /**
     * 密文的特征：每个字节均匀分布 → rms 稳定在 18918 附近（均匀分布的方差）。
     *
     * <p>这条判据比「峰值接近满量程」可靠得多 —— 压得再狠的音乐，rms 也很难过 10000。
     */
    private static void testPcmCipher() {
        byte[] rnd = new byte[4096];
        new java.util.Random(7).nextBytes(rnd);
        PcmProbe.Stats s = PcmProbe.scan(rnd, rnd.length);
        check("随机字节：rms 接近 18918（实测 " + Math.round(s.rms) + "）",
                s.rms > 16000 && s.rms < 21000);
        check("随机字节判成「疑似密文」", s.verdict().contains("encrypted"));
        check("随机字节不算有声", !s.audible());
    }

    /** 对端分块偶尔切在采样中间：半个采样必须被丢掉，而不是算出一个错值。 */
    private static void testPcmOddLength() {
        byte[] pcm = {0x01, 0x02, 0x03};
        PcmProbe.Stats s = PcmProbe.scan(pcm, pcm.length);
        check("奇数长度只算完整的采样（3B → 1 个）", s.samples == 1);
        check("奇数长度：参与统计的字节数是 2", s.bytes == 2);
        check("空指针/零长不抛异常", PcmProbe.scan(null, 0).samples == 0);
    }

    /**
     * 「像不像噪声」——用来把**真密文**和**很响的人声**分开。
     *
     * 现场（17:30:24）一次丢掉 8 个播报块，日志写的理由是 rms 18471 ≥ 16000「像密文」，
     * 但那串 rms 是 18471 → 18263 → … → 16256，一路跟着语音包络往下走 —— 那是人声，
     * 不是密文（密文的 rms 稳定在 18918 附近，不会跟着句子起伏）。
     * 每丢一块就是 32ms 的洞，播报自然「一顿一顿」。
     */
    private static void testPcmNoiseLike() {
        // 1) 正弦：相邻样本连续 → 不是噪声（即使把它推到很响）
        int n = 2048;
        byte[] loud = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            int v = (int) Math.round(Math.sin(2 * Math.PI * 300 * i / 16000.0) * 24000);
            loud[i * 2] = (byte) (v & 0xff);
            loud[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        check("很响的正弦不算噪声（rms 高但样本是连续的）",
                !PcmProbe.noiseLike(loud, loud.length));
        check("很响的正弦 rms 确实超过 16000（旧判据会把它当密文丢掉）",
                PcmProbe.scan(loud, loud.length).rms > 16000);

        // 2) 随机字节：就是密文/噪声的样子
        byte[] rnd = new byte[4096];
        new java.util.Random(7).nextBytes(rnd);
        check("随机字节判成噪声", PcmProbe.noiseLike(rnd, rnd.length));

        // 3) 静音、过短、空指针都不算噪声（不该因此丢数据）
        check("全 0 不算噪声", !PcmProbe.noiseLike(new byte[4096], 4096));
        check("短到分不出相关性时保守判「不是噪声」", !PcmProbe.noiseLike(new byte[]{1, 2}, 2));
        check("空指针不抛异常", !PcmProbe.noiseLike(null, 0));
    }

    /** 跨块累计：整场会话「到底有没有声音」靠它，不能只看最后一块。 */
    private static void testPcmAccumulator() {
        byte[] silent = new byte[4096];
        int samples = 2048;
        byte[] sine = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            int v = (int) Math.round(3000 * Math.sin(2 * Math.PI * 440 * i / 44100.0));
            sine[i * 2] = (byte) (v & 0xff);
            sine[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        PcmProbe.Accum ac = new PcmProbe.Accum();
        ac.add(silent, silent.length);
        ac.add(sine, sine.length);
        check("累计 2 块", ac.blocks() == 2);
        check("只有 1 块有声", ac.audibleBlocks() == 1);
        check("只有 1 块全静音", ac.silentBlocks() == 1);
        check("累计 rms 落在两者之间（" + Math.round(ac.rms()) + "）",
                ac.rms() > 500 && ac.rms() < 5000);
        check("累计结论不是「全静音」", !ac.summary().verdict().contains("all silent"));
        ac.reset();
        check("reset 后回到零", ac.blocks() == 0 && ac.peak() == 0 && ac.rms() == 0);
    }

    // ------------------------------------------------------------ 日志打包

    /**
     * 导出的 zip 是「只有一次机会」的东西：在车机上点一次导出，拿到的东西解不开，
     * 现场就没了。所以这里真的压一遍、再解回来逐条核对。
     */
    private static void testLogPack() {
        String name = LogPack.zipName(0L);
        check("zip 名带时间戳 " + name, name.matches("carone-logs-\\d{8}-\\d{6}\\.zip"));
        check("时间戳长度 15 " + LogPack.stamp(0L), LogPack.stamp(0L).length() == 15);
        check("条序号两位、越新越大 " + LogPack.historyName(3, "session-20261029-153001.log"),
                "session-03-20261029-153001.log".equals(
                        LogPack.historyName(3, "session-20261029-153001.log")));
        check("序号 12 不再补零", "session-12-20261029-153001.log".equals(
                LogPack.historyName(12, "session-20261029-153001.log")));

        // 中文 / 空格 / 斜杠都必须变成安全字符，否则 PC 上解出一堆乱码目录
        String bad = LogPack.safe("日志 run/2026-10-29 backup.log");
        boolean clean = bad.length() > 0;
        for (int i = 0; i < bad.length(); i++) {
            char c = bad.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                clean = false;
            }
        }
        check("条目名只留 ASCII 安全字符 -> " + bad, clean);
        check("斜杠不会留在条目名里（会被当成目录）", bad.indexOf('/') < 0);

        java.util.Set<String> used = new java.util.HashSet<>();
        check("首个重名保持原名", "a.log".equals(LogPack.unique("a.log", used)));
        check("第二个重名加后缀", "a-2.log".equals(LogPack.unique("a.log", used)));
        check("第三个重名继续加", "a-3.log".equals(LogPack.unique("a.log", used)));

        List<LogPack.Item> items = new ArrayList<>();
        items.add(new LogPack.Item("info.txt", "包说明\n中文也要能读".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        items.add(new LogPack.Item("run-full.log", "12:00:01 I/DBG: hello\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        // 同名两条：现实的撞名场景（同一毫秒建的两个会话文件），压的时候不许抛
        items.add(new LogPack.Item("dup.log", "one".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        items.add(new LogPack.Item("dup.log", "two".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        boolean zipped = true;
        try {
            LogPack.zip(bos, items);
        } catch (Throwable e) {
            check("打包不抛异常（" + e + "）", false);
            zipped = false;
        }
        check("打包不抛异常", zipped);
        byte[] zip = bos.toByteArray();
        check("zip 有 magic 头 PK\\003\\004", zip.length > 4 && zip[0] == 'P' && zip[1] == 'K');

        int entries = 0;
        boolean namesOk = true;
        boolean contentOk = false;
        boolean dupHandled = false;
        try {
            java.util.zip.ZipInputStream zin =
                    new java.util.zip.ZipInputStream(new ByteArrayInputStream(zip));
            java.util.zip.ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                entries++;
                String n = e.getName();
                if (n.indexOf('/') >= 0 || n.indexOf('\\') >= 0) {
                    namesOk = false;
                }
                ByteArrayOutputStream ob = new ByteArrayOutputStream();
                byte[] buf = new byte[512];
                int read;
                while ((read = zin.read(buf)) > 0) {
                    ob.write(buf, 0, read);
                }
                String text = new String(ob.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                if ("info.txt".equals(n) && text.indexOf("中文也要能读") >= 0) {
                    contentOk = true;
                }
                if ("dup-2.log".equals(n) && "two".equals(text)) {
                    dupHandled = true;
                }
            }
        } catch (Throwable e) {
            check("解回 zip 不抛异常（" + e + "）", false);
        }
        check("条目一个不少（4 条）", entries == 4);
        check("条目名里没有目录分隔符", namesOk);
        check("UTF-8 内容原样回来", contentOk);
        check("重名自动变 dup-2.log 且内容不串", dupHandled);
    }

    // ------------------------------------------------------------ 手动连接连谁

    /**
     * 「这一遍连谁」只有三条规矩，写死在这里：
     * 网段里真有另一台设备 → 连它；一台都没有 → 连本机回环；两个都没有 → 这一遍找不到。
     *
     * 顺带钉住「空字符串不算命中」：扫描结果里混进一个空地址就会连到 `:7240` 去，
     * 现场表现为「扫到了却连不上」。
     */

    /**
     * 浏览器那条 WS 的二进制帧布局。
     *
     * <p>这几段是纯字节拼接，错一个字节的后果是「页面一帧都不出、而且不报错」——
     * 第 160 章就栽在这里：`ByteArray(8 + sps + pps)` 少算一个字节，
     * `System.arraycopy` 抛越界，被外层「处理一帧失败」的 catch 吞掉，
     * 于是每一张关键帧都没送出去。
     */
    private static void testWebFrames() {
        byte[] sps = new byte[]{(byte) 0x67, (byte) 0x64, 0x00, 0x28, (byte) 0xac, (byte) 0xd9,
                0x40, 0x78, 0x02, 0x27, (byte) 0xe5, (byte) 0x84, 0x00};   // 13B
        byte[] pps = new byte[]{(byte) 0x68, (byte) 0xeb, (byte) 0xe3, (byte) 0xcb};  // 4B

        byte[] cfg = WebFrames.videoConfig(1920, 1080, sps, pps);
        check("参数集帧不为空", cfg != null);
        if (cfg == null) {
            return;
        }
        check("参数集帧总长 = 9 + sps + pps", cfg.length == WebFrames.CONFIG_OVERHEAD + sps.length + pps.length);
        check("类型字节 = 1", cfg[0] == WebFrames.TYPE_CONFIG);
        check("宽高是大端 1920x1080",
                (cfg[1] & 0xff) == 0x07 && (cfg[2] & 0xff) == 0x80
                        && (cfg[3] & 0xff) == 0x04 && (cfg[4] & 0xff) == 0x38);
        check("SPS 长度字段", ((cfg[5] & 0xff) << 8 | (cfg[6] & 0xff)) == sps.length);
        check("SPS 字节原样", cfg[7] == sps[0] && cfg[7 + sps.length - 1] == sps[sps.length - 1]);
        int ppsLenAt = 7 + sps.length;
        check("PPS 长度字段", ((cfg[ppsLenAt] & 0xff) << 8 | (cfg[ppsLenAt + 1] & 0xff)) == pps.length);
        check("PPS 字节原样（末尾不能越界）",
                cfg[ppsLenAt + 2] == pps[0]
                        && cfg[ppsLenAt + 2 + pps.length - 1] == pps[pps.length - 1]);

        // 极端一点的参数集：长度 255 也要能放得下（长度字段是大端两字节）
        byte[] bigSps = new byte[255];
        bigSps[0] = (byte) 0x67;
        byte[] big = WebFrames.videoConfig(1280, 720, bigSps, pps);
        check("255 字节的 SPS 也能装下",
                big != null && big.length == WebFrames.CONFIG_OVERHEAD + 255 + pps.length);

        byte[] au = new byte[]{0, 0, 0, 1, 0x65, 1, 2, 3, 4, 5};
        byte[] vf = WebFrames.videoFrame(au, true);
        check("视频帧总长 = 2 + AU", vf != null && vf.length == WebFrames.VIDEO_OVERHEAD + au.length);
        check("视频帧类型 = 2、关键帧标志 = 1", vf != null && vf[0] == WebFrames.TYPE_VIDEO && vf[1] == 1);
        check("视频帧 payload 原样", vf != null && vf[2] == 0 && vf[2 + au.length - 1] == 5);
        byte[] pf = WebFrames.videoFrame(au, false);
        check("非关键帧标志 = 0", pf != null && pf[1] == 0);
        check("太短的 AU 直接拒绝", WebFrames.videoFrame(new byte[]{1, 2, 3}, true) == null);
        check("没有参数集就拒绝", WebFrames.videoConfig(1920, 1080, null, pps) == null);
    }


    
    /**
     * B 图识别。
     *
     * <p>浏览器那条路 PTS=DTS，B 图会被「按解码顺序显示」（静态没事、一动就花），
     * 所以要把**非参考**的 B 图挑出来不送。判据两个：`slice_type % 5 == 1`（B）
     * 且 `nal_ref_idc == 0`（不被参考，丢了不破链）。
     */
    private static void testBSlices() {
        // type 1 = 非 IDR 切片；nal_ref_idc 在 NAL 头的高两位
        byte[] p = sliceWithType(2, 1, 0);
        byte[] bRef = sliceWithType(2, 1, 1);
        byte[] bNonRef = sliceWithType(0, 1, 1);
        byte[] iSlice = sliceWithType(0, 1, 2);
        byte[] idr = sliceWithType(3, 5, 2);

        check("P 切片 slice_type = 0",
                AvcStream.sliceType(p, 4, p.length - 4) == 0);
        check("B 切片 slice_type = 1",
                AvcStream.sliceType(bNonRef, 4, bNonRef.length - 4) == 1);
        check("I 切片 slice_type = 2",
                AvcStream.sliceType(iSlice, 4, iSlice.length - 4) == 2);
        check("非参考 B 图要认出来", AvcStream.isNonRefBSlice(bNonRef));
        check("被参考的 B 图不能丢（会破链）", !AvcStream.isNonRefBSlice(bRef));
        check("P 图不是 B 图", !AvcStream.isNonRefBSlice(p));
        check("I 切片不是 B 图", !AvcStream.isNonRefBSlice(iSlice));
        check("IDR 不是 B 图", !AvcStream.isNonRefBSlice(idr));
        check("参数集不算 B 图", !AvcStream.isNonRefBSlice(nal(7, 6)));
    }

    /** 造一个带 first_mb_in_slice / slice_type 的切片 NAL（指数哥伦布编码）。 */
    private static byte[] sliceWithType(int nalRefIdc, int type, int sliceType) {
        StringBuilder sb = new StringBuilder();
        appendUe(sb, 0);              // first_mb_in_slice = 0（每张图第一片）
        appendUe(sb, sliceType);
        while (sb.length() % 8 != 0) {
            sb.append('0');
        }
        int body = sb.length() / 8;
        byte[] out = new byte[4 + 1 + body];
        out[3] = 1;
        out[4] = (byte) (((nalRefIdc & 3) << 5) | (type & 0x1f));
        for (int i = 0; i < body; i++) {
            int v = 0;
            for (int b = 0; b < 8; b++) {
                v = (v << 1) | (sb.charAt(i * 8 + b) == '1' ? 1 : 0);
            }
            out[5 + i] = (byte) v;
        }
        return out;
    }

    private static void appendUe(StringBuilder sb, int value) {
        int code = value + 1;
        int nb = 31 - Integer.numberOfLeadingZeros(code);
        for (int i = 0; i < nb; i++) {
            sb.append('0');
        }
        for (int i = nb; i >= 0; i--) {
            sb.append(((code >> i) & 1) == 1 ? '1' : '0');
        }
    }


    private static void testPeerPick() {
        List<String> none = new ArrayList<String>();
        List<String> one = new ArrayList<String>();
        one.add("192.168.31.7");

        check("网段里有另一台 → 连它（即使本机回环也开着）",
                "192.168.31.7".equals(PeerPick.choose(true, one)));
        check("网段里有另一台、本机没开 → 还是连它",
                "192.168.31.7".equals(PeerPick.choose(false, one)));
        check("网段里一台都没有、本机开着 → 连本机自己",
                PeerPick.SELF.equals(PeerPick.choose(true, none)));
        check("两个都没有 → 这一遍没有结果", PeerPick.choose(false, none) == null);
        check("本机地址就是 127.0.0.1", "127.0.0.1".equals(PeerPick.SELF));

        List<String> blank = new ArrayList<String>();
        blank.add("");
        check("空字符串不算命中", PeerPick.choose(false, blank) == null);
        check("空字符串不算命中（本机开着时退回本机）",
                PeerPick.SELF.equals(PeerPick.choose(true, blank)));
    }

    // ------------------------------------------------------------ 浏览器地址

    /**
     * 地址判据（对齐 wheelplay）：framework transport 是权威，接口名只补它不报的那几类。
     *
     * <p>这几条钉住的是「给了一个车机连不上的地址」那类现场问题：热点当 Wi-Fi 报、
     * VPN 排到第一、公网/链路本地地址混进候选、同一块网卡出现两次。
     */
    private static void testLanAddresses() {
        check("wlan0 没有 transport 也是 Wi-Fi",
                LanAddresses.classify("wlan0", null) == LanAddresses.Kind.WIFI);
        check("ap0 是热点", LanAddresses.classify("ap0", null) == LanAddresses.Kind.HOTSPOT);
        check("swlan0 是热点",
                LanAddresses.classify("swlan0", null) == LanAddresses.Kind.HOTSPOT);
        check("rndis0 是 USB 共享",
                LanAddresses.classify("rndis0", null) == LanAddresses.Kind.USB);
        check("p2p0 是 Wi-Fi 直连",
                LanAddresses.classify("p2p0", null) == LanAddresses.Kind.P2P);
        check("tun0 是 VPN", LanAddresses.classify("tun0", null) == LanAddresses.Kind.VPN);
        check("rmnet_data0 是移动网络",
                LanAddresses.classify("rmnet_data0", null) == LanAddresses.Kind.CELLULAR);
        check("eth0 是网线", LanAddresses.classify("eth0", null) == LanAddresses.Kind.ETHERNET);
        check("framework 说是 Wi-Fi，就算接口名叫 ap0 也按 Wi-Fi",
                LanAddresses.classify("ap0", LanAddresses.Kind.WIFI) == LanAddresses.Kind.WIFI);
        check("VPN 的 transport 压过接口名",
                LanAddresses.classify("wlan0", LanAddresses.Kind.VPN) == LanAddresses.Kind.VPN);

        List<LanAddresses.Entry> list = new ArrayList<LanAddresses.Entry>();
        list.add(new LanAddresses.Entry("ap0", "192.168.43.1", LanAddresses.Kind.HOTSPOT, false));
        list.add(new LanAddresses.Entry("wlan0", "192.168.31.23", LanAddresses.Kind.WIFI, true));
        list.add(new LanAddresses.Entry("tun0", "10.8.0.2", LanAddresses.Kind.VPN, false));
        list.add(new LanAddresses.Entry("wlan0", "192.168.31.23", LanAddresses.Kind.WIFI, true));
        List<LanAddresses.Entry> ranked = LanAddresses.rank(list);
        check("去重：同一块网卡同一个地址只留一条", ranked.size() == 3);
        check("Wi-Fi 排在热点前面（与 wheelplay 一致）",
                "wlan0".equals(ranked.get(0).getIface()));
        check("热点排在 VPN 前面", "ap0".equals(ranked.get(1).getIface()));
        check("VPN 垫底", "tun0".equals(ranked.get(2).getIface()));
        check("展示用的来源带类型和接口名",
                "Wi-Fi · wlan0".equals(ranked.get(0).getSource()));
        check("回环兜底就是 127.0.0.1",
                "127.0.0.1".equals(LanAddresses.loopbackOnly().getAddress()));
    }

    private static void testVendorDetect() {
        // 老档位值不能挪：用户升级前后保存的 choice 必须还指向同一家
        check("OPPO 档位值固定为 0", VendorDetect.MODE_OPLUS == 0);
        check("手动档位值固定为 1", VendorDetect.MODE_PEER == 1);
        check("小米档位值是新值 2", VendorDetect.MODE_XIAOMI == 2);
        check("vivo 档位值是新值 3", VendorDetect.MODE_VIVO == 3);
        check("荣耀档位值固定为 4（对齐 CarMode SourceProfile.HONOR）", VendorDetect.MODE_HONOR == 4);

        // 按 manufacturer + brand 识别；前缀/大小写都要认
        check("小米 manufacturer 认出小米档",
                VendorDetect.detect("Xiaomi", "xiaomi") == VendorDetect.MODE_XIAOMI);
        check("红米 brand 认出小米档",
                VendorDetect.detect("Xiaomi", "Redmi") == VendorDetect.MODE_XIAOMI);
        check("POCO 认出小米档",
                VendorDetect.detect("POCO", "POCO") == VendorDetect.MODE_XIAOMI);
        check("vivo 认出 vivo 档",
                VendorDetect.detect("vivo", "vivo") == VendorDetect.MODE_VIVO);
        check("iQOO 认出 vivo 档",
                VendorDetect.detect("vivo", "iQOO") == VendorDetect.MODE_VIVO);
        check("OPPO 认出 OPPO 档",
                VendorDetect.detect("OPPO", "OPPO") == VendorDetect.MODE_OPLUS);
        check("一加认出 OPPO 档",
                VendorDetect.detect("OnePlus", "OnePlus") == VendorDetect.MODE_OPLUS);
        check("realme 认出 OPPO 档",
                VendorDetect.detect("realme", "realme") == VendorDetect.MODE_OPLUS);
        check("只填 brand 也能认（manufacturer 为空）",
                VendorDetect.detect("", "Xiaomi") == VendorDetect.MODE_XIAOMI);

        // 荣耀按 CarMode 的判据单独认；真正不认识的仍返回 null
        check("HONOR 认出荣耀档", VendorDetect.detect("HONOR", "HONOR") == VendorDetect.MODE_HONOR);
        check("只填 brand 也能认荣耀", VendorDetect.detect("", "honor") == VendorDetect.MODE_HONOR);
        check("三星不识别（返回 null）", VendorDetect.detect("samsung", "samsung") == null);
        check("两个字段都空返回 null", VendorDetect.detect(null, null) == null);
    }


    private static void testClusterProfiles() {
        ClusterProfile p = ClusterProfile.defaults();
        check("九号5寸档位 848x480@20", p.getWidth() == 848 && p.getHeight() == 480 && p.getFps() == 20);
        check("九号5寸走 UDP 直连", p.getTransport() == ClusterTransport.DIRECT);
        check("七寸走 KCP", ClusterProfile.sevenInch().getTransport() == ClusterTransport.KCP);
        check("台铃走 PXC JPEG", ClusterProfile.tailing43().getTransport() == ClusterTransport.TAILING_TCP
                && ClusterProfile.tailing43().getCodec() == ClusterCodec.JPEG);
        check("极核走 PXC H264", ClusterProfile.zeeho62().getTransport() == ClusterTransport.ZEEHO_TCP);
        float[] fit = ClusterProfile.defaults().rect(1600, 900);
        check("FIT 不越界", fit[0] >= 0 && fit[1] >= 0 && fit[2] <= 848 && fit[3] <= 480);

        // CarWithin android-v1.0.10 全量同步：车型 / 协议档 / 匹配规则
        check("车型数 72（原59+CarWithin1.2.1新增13，不含浏览器）", ClusterModel.values().length == 72);

        // 品牌-车型二级目录：顺序对齐 CarWithin android 1.2.1 instrumentBrands，16 品牌 / 72 型号全覆盖
        check("品牌分组共16个", ClusterBrands.getBrands().size() == 16);
        java.util.Set<ClusterModel> grouped = new java.util.HashSet<>();
        for (ClusterBrands.Brand b : ClusterBrands.getBrands()) {
            for (ClusterModel m : b.getModels()) {
                check("分组型号不重复-" + m.name(), grouped.add(m));
            }
        }
        check("品牌分组覆盖全部72型号", grouped.size() == ClusterModel.values().length);
        check("九号品牌3款且首款为4.3寸",
                ClusterBrands.getBrands().get(0).getName().equals("九号")
                && ClusterBrands.getBrands().get(0).getModels().size() == 3
                && ClusterBrands.getBrands().get(0).getModels().get(0) == ClusterModel.NINEBOT_JPEG43);
        check("高金品牌插入贝纳利之后", ClusterBrands.getBrands().get(7).getName().equals("高金")
                && ClusterBrands.getBrands().get(7).getModels().size() == 1
                && ClusterBrands.getBrands().get(7).getModels().get(0) == ClusterModel.GAOKIN_STORR500);
        check("春风品牌11款", ClusterBrands.getBrands().get(3).getModels().size() == 11);
        check("凯越品牌10款", ClusterBrands.getBrands().get(14).getName().equals("凯越")
                && ClusterBrands.getBrands().get(14).getModels().size() == 10);
        check("摩托莫里尼收尾1款", ClusterBrands.getBrands().get(15).getName().equals("摩托莫里尼")
                && ClusterBrands.getBrands().get(15).getModels().size() == 1);
        check("型号反查所属品牌", ClusterBrands.brandIndexOf(ClusterModel.ZXMOTO_500RR_2026) == 13
                && ClusterBrands.modelIndexOf(13, ClusterModel.ZXMOTO_500RR_2026) == 2);
        check("默认展开品牌定位", ClusterBrands.initialBrandIndex(ClusterModel.TAILING) == 1
                && ClusterBrands.initialBrandIndex(ClusterModel.NINEBOT_FIVE) == 0);
        // CarWithin 1.2.1 新实验档分组定位
        check("新实验档分组定位", ClusterBrands.brandIndexOf(ClusterModel.BENELLI_552X_2026) == 6
                && ClusterBrands.brandIndexOf(ClusterModel.VOGE_250RR) == 8
                && ClusterBrands.brandIndexOf(ClusterModel.QJ_XIAO_600_2024) == 11
                && ClusterBrands.brandIndexOf(ClusterModel.HONDA_NWZ150) == 4);
        // CarWithin main 同步：本田 NWG150 7 寸 + 极核 CFDL 内部名兼容
        check("NWG150 档位 1024x608@30 走本田协议", ClusterModel.HONDA_NWG150.getProfile().getWidth() == 1024
                && ClusterModel.HONDA_NWG150.getProfile().getHeight() == 608
                && ClusterModel.HONDA_NWG150.getProfile().getFps() == 30
                && ClusterModel.HONDA_NWG150.getProfile().getTransport() == ClusterTransport.NS150LA_TCP);
        check("NWG150 支持 AP 且设备名匹配", ClusterModel.HONDA_NWG150.getSupportsAp()
                && ClusterModel.HONDA_NWG150.matches("NWG150-A1B2C3")
                && ClusterModel.HONDA_NWG150.matches("DIRECT-go-NWG150-A1B2C3"));
        check("极核 CFDL 内部名也算同一仪表", ClusterModel.matchesZeehoHuName("ZEEHO-A1B2C3", "ZEEHO-A1B2C3")
                && ClusterModel.matchesZeehoHuName("ZEEHO-A1B2C3", "CFDL01-A1B2"));
        check("极核改名不认陌生名", !ClusterModel.matchesZeehoHuName("ZEEHO-A1B2C3", "ZEEHO-FFFFFF")
                && !ClusterModel.matchesZeehoHuName("ZEEHO-A1B2C3", "TL-DASH-ABCDEF")
                && !ClusterModel.matchesZeehoHuName(null, "CFDL01-A1B2"));
        check("原五档编号不变", ClusterModel.at(0) == ClusterModel.NINEBOT_FIVE
                && ClusterModel.at(4) == ClusterModel.ZEEHO);
        check("越界编号兜底九号5寸", ClusterModel.at(999) == ClusterModel.NINEBOT_FIVE);
        check("云摩 625X 档位", ClusterProfile.kove625x().getWidth() == 640
                && ClusterProfile.kove625x().getHeight() == 480
                && ClusterProfile.kove625x().getFps() == 10
                && ClusterProfile.kove625x().getCodec() == ClusterCodec.JPEG
                && ClusterProfile.kove625x().getTransport() == ClusterTransport.YUNMO_TCP);
        check("摩托莫里尼同云摩族", ClusterProfile.moriniXCape1200().getWidth() == 1024
                && ClusterProfile.moriniXCape1200().getTransport() == ClusterTransport.YUNMO_TCP);
        check("首驱 4.3 档位", ClusterProfile.shouqu43().getWidth() == 480
                && ClusterProfile.shouqu43().getHeight() == 208
                && ClusterProfile.shouqu43().getTransport() == ClusterTransport.SHOUQU_JPEG_TCP);
        check("首驱 6.2 码率 2M", ClusterProfile.shouquSq(1024, 512).getBitrate() == 2000000);
        check("凯越 450RR 档位", ClusterProfile.kove450RR().getFps() == 30
                && ClusterProfile.kove450RR().getTransport() == ClusterTransport.KOVE_450RR_TCP);
        check("凯越 800X 竖屏档位", ClusterProfile.kove800XHard().getWidth() == 592
                && ClusterProfile.kove800XHard().getHeight() == 800);
        check("极核 SE+ 独立协议", ClusterProfile.zeehoSePlus().getTransport() == ClusterTransport.ZEEHO_SE_PLUS_TCP);
        check("极核 AE2 独立协议", ClusterProfile.zeehoAe2().getTransport() == ClusterTransport.ZEEHO_AE2_TCP);
        check("极核 AE5i/AE4i 走老极核 TCP", ClusterProfile.zeehoAe5i().getTransport() == ClusterTransport.ZEEHO_TCP
                && ClusterProfile.zeehoAe4i().getWidth() == 2048);
        check("EasyConn 族识别", ClusterTransport.EASYCONN_TCP.isEasyConn()
                && ClusterTransport.NS150LA_TCP.isEasyConn()
                && ClusterTransport.RT150E_TCP.isEasyConn()
                && !ClusterTransport.ZEEHO_TCP.isEasyConn());
        check("PXC 族含极核新协议", ClusterTransport.ZEEHO_SE_PLUS_TCP.isPxc()
                && ClusterTransport.TAILING_TCP.isPxc() && !ClusterTransport.YUNMO_TCP.isPxc());
        check("EasyConn 包名：赛科龙", ClusterTransport.RT150E_TCP.pxcPackage("x").equals("net.easyconn.carman.easyride"));
        check("EasyConn 包名：本田", ClusterTransport.NS150GX_TCP.pxcPackage("x").equals("com.sundirohonda.app"));
        check("SE+ 尺寸协商限制横屏偶数", ClusterProfile.zeehoSePlus().acceptsMediaSize(1600, 768)
                && !ClusterProfile.zeehoSePlus().acceptsMediaSize(800, 481));
        check("AE2 尺寸协商有界", ClusterProfile.zeehoAe2().acceptsMediaSize(1024, 480)
                && !ClusterProfile.zeehoAe2().acceptsMediaSize(100, 100));
        check("台铃尺寸须精确匹配", ClusterProfile.tailing43().acceptsMediaSize(480, 272)
                && !ClusterProfile.tailing43().acceptsMediaSize(480, 273));
        check("首驱用 AP 网关", ClusterModel.SHOUQU_43.getUsesNamedAp() && ClusterModel.SHOUQU_43.getApGateway() == null);
        check("凯越 AP 网关 192.168.13.1", "192.168.13.1".equals(ClusterModel.KOVE_450RR.getApGateway()));
        check("云摩 AP 网关 192.168.4.1", "192.168.4.1".equals(ClusterModel.KOVE_625X.getApGateway()));
        check("首驱设备名匹配", ClusterModel.SHOUQU_43.matches("WJMT_ABCD1234")
                && ClusterModel.SHOUQU_43.matches("DIRECT-WJMT_X") && !ClusterModel.SHOUQU_43.matches("ZEEHO-ABCDEF"));
        check("凯越625X 设备名匹配", ClusterModel.KOVE_625X.matches("KY_ADV_1234")
                && !ClusterModel.KOVE_625X.matches("TL-DASH-ABCDEF"));
        check("本田设备名匹配", ClusterModel.HONDA_NS150LA.matches("DIRECT-go-SDH-001")
                && ClusterModel.HONDA_NS125LA.matches("DIRECT-LA-ABC"));
        check("赛科龙设备名匹配", ClusterModel.ZONGSHEN_RT150E.matches("ZS_12345"));
        check("春风设备名匹配", ClusterModel.CFMOTO_5.matches("CFMOTO-1234")
                && ClusterModel.CFMOTO_62.matches("DIRECT-CFMOTO_AB"));
        check("台铃/极核老匹配不回退", ClusterModel.TAILING.matches("TL-DASH-ABCDEF")
                && ClusterModel.ZEEHO.matches("ZEEHO-ABCDEF"));

        // CarWithin 1.1.0 对齐：编号只在末尾追加，新 transport ordinal 与上游 StreamProfile 一致
        check("新档位 ordinal 与上游一致", ClusterTransport.THINKERRIDE_TCP.ordinal() == 16
                && ClusterTransport.EASYCONN_BLE_TCP.ordinal() == 17
                && ClusterTransport.CFMOTO_800MTX_TCP.ordinal() == 18
                && ClusterTransport.ZONTES_150D_TCP.ordinal() == 19);
        check("新档位编号在老档之后", ClusterModel.values().length == 72
                && ClusterModel.HONDA_NWG150.ordinal() == 35
                && ClusterModel.ZONTES_150D.ordinal() == 45
                && ClusterModel.HONDA_NWF150.ordinal() == 46
                && ClusterModel.ZXMOTO_500RR_2026.ordinal() == 58
                && ClusterModel.VOGE_250RR.ordinal() == 59
                && ClusterModel.BENELLI_552X_2026.ordinal() == 71);
        check("CarWithin1.2.1 新 transport 编号", ClusterTransport.PXC_HEARTBEAT_TCP.ordinal() == 28
                && ClusterTransport.STORR500_TCP.ordinal() == 29
                && ClusterTransport.PXC_LEGACY.ordinal() == 30
                && ClusterTransport.PXC_NK_ADVANCED.ordinal() == 31
                && ClusterTransport.PXC_552X_25.ordinal() == 32
                && ClusterTransport.VOGE_PXC.ordinal() == 33
                && ClusterTransport.TAILING_SEVEN.ordinal() == 34);
        check("极核 AE3 按 1600x770 协商", ClusterProfile.zeehoAe3().getWidth() == 1600
                && ClusterProfile.zeehoAe3().getHeight() == 770
                && ClusterProfile.zeehoAe3().getUsesNewZeehoMedia()
                && ClusterProfile.zeehoAe3().acceptsMediaSize(1600, 770));
        check("ThinkerRide 档参数与热点", ClusterProfile.thinkerRide(1280, 640).getBitrate() == 1280 * 640 * 3
                && ClusterProfile.thinkerRide(1280, 640).getTransport() == ClusterTransport.THINKERRIDE_TCP
                && ClusterModel.KOVE_450R.getSupportsAp()
                && ClusterModel.KOVE_800X.getApGateway() == null);
        check("新 EasyConn 变体归族", ClusterTransport.EASYCONN_BLE_TCP.isEasyConn()
                && ClusterTransport.CFMOTO_800MTX_TCP.isEasyConn()
                && ClusterTransport.ZONTES_150D_TCP.isEasyConn()
                && "net.easyconn.carman.easyride".equals(ClusterTransport.ZONTES_150D_TCP.pxcPackage("x")));
        check("升仕 150D 走凯越热点网关", "192.168.13.1".equals(ClusterModel.ZONTES_150D.getApGateway()));
        // ThinkerRide 封包纯布局守护
        byte[] trCtl = ClusterThinkerFrames.INSTANCE.controlJson("{}");
        check("ThinkerRide 控制帧头尾", trCtl.length == 9 && trCtl[0] == (byte) 0xfd && trCtl[1] == (byte) 0xee
                && trCtl[trCtl.length - 1] == (byte) 0xff);
        check("ThinkerRide 握手/视频头长度", ClusterThinkerFrames.INSTANCE.handshake().length == 290
                && ClusterThinkerFrames.INSTANCE.videoHeader(1280, 640).length == 69);
        byte[] trHead = ClusterThinkerFrames.INSTANCE.videoHeader(1280, 640);
        check("ThinkerRide 视频头尺寸在末尾", ((trHead[65] & 0xff) << 8 | (trHead[66] & 0xff)) == 1280
                && ((trHead[67] & 0xff) << 8 | (trHead[68] & 0xff)) == 640);
        try {
            java.io.DataInputStream trIn = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(new byte[]{2, 1, 0, 0, 0, 0}));
            check("ThinkerRide 心跳帧要回应", ClusterThinkerFrames.INSTANCE.readControl(trIn)
                    && ClusterThinkerFrames.INSTANCE.getKeepalive().length == 6);
        } catch (Throwable ignored) {
            check("ThinkerRide 心跳帧要回应", false);
        }

        // CarWithin android-v1.1.5 增量：8 个新 transport / 13 个新档 / ZXMOTO 协议
        check("1.1.5 新 transport ordinal 对齐上游", ClusterTransport.NWT150_PRO_2025_TCP.ordinal() == 20
                && ClusterTransport.ZXMOTO_820R_TCP.ordinal() == 21
                && ClusterTransport.UFR150VVL_TCP.ordinal() == 22
                && ClusterTransport.QJ600RS_TCP.ordinal() == 23
                && ClusterTransport.KOVE800X_TRAVEL23_TCP.ordinal() == 24
                && ClusterTransport.RC401_TCP.ordinal() == 25
                && ClusterTransport.VOGE_SR250GT_TCP.ordinal() == 26
                && ClusterTransport.ZXMOTO_500RR_TCP.ordinal() == 27);
        check("1.1.5 新 EasyConn 变体归族", ClusterTransport.NWT150_PRO_2025_TCP.isEasyConn()
                && ClusterTransport.UFR150VVL_TCP.isEasyConn()
                && ClusterTransport.QJ600RS_TCP.isEasyConn()
                && ClusterTransport.KOVE800X_TRAVEL23_TCP.isEasyConn()
                && ClusterTransport.RC401_TCP.isEasyConn()
                && ClusterTransport.VOGE_SR250GT_TCP.isEasyConn()
                && !ClusterTransport.ZXMOTO_820R_TCP.isEasyConn()
                && !ClusterTransport.ZXMOTO_500RR_TCP.isEasyConn());
        check("新变体 mDNS 包名", "net.easyconn.carman.neutral".equals(ClusterTransport.RC401_TCP.pxcPackage("x"))
                && "com.steelmate.hjcnmoto".equals(ClusterTransport.UFR150VVL_TCP.pxcPackage("x"))
                && ClusterTransport.VOGE_SR250GT_TCP.getUsesMtxHandshake());
        check("1.1.5 新档参数", ClusterModel.HONDA_NWF150.getProfile().getHeight() == 726
                && ClusterModel.ZXMOTO_820R.getProfile().getWidth() == 1600
                && ClusterModel.ZXMOTO_500RR_2025.getProfile().getWidth() == 800
                && ClusterModel.ZONGSHEN_RT250.getProfile().getScale() == ClusterScale.STRETCH);
        check("500RR 双年款分别记网关", "192.168.13.1".equals(ClusterModel.ZXMOTO_500RR_2025.getApGateway())
                && "192.168.21.1".equals(ClusterModel.ZXMOTO_500RR_2026.getApGateway())
                && "192.168.49.1".equals(ClusterModel.WUYANG_NWT150_PRO_2025.getApGateway())
                && "192.168.0.1".equals(ClusterModel.HONDA_NWF150.getApGateway())
                && ClusterModel.ZXMOTO_500RR_2026.getSupportsAp());
        check("550ES 供应商代号身份校验", ClusterModel.matchesQj550EsHuName("qj_moto_P2P_4410", "GZLH03-DC0D")
                && ClusterModel.matchesQj550EsHuName("qj_moto_P2P_4410", "qj_moto_p2p_4410")
                && !ClusterModel.matchesQj550EsHuName("qj_moto_P2P_4410", "ZEEHO-ABCDEF"));
        // 极核 SE+/AE2 与 550ES 走 PXC 会话（分发前提），550ES 用专用 HUName 校验而非极核规则
        check("极核族 PXC 分发前提", ClusterTransport.ZEEHO_SE_PLUS_TCP.isZeeho()
                && ClusterTransport.ZEEHO_AE2_TCP.isZeeho()
                && ClusterTransport.ZEEHO_TCP.isZeeho()
                && !ClusterTransport.TAILING_TCP.isZeeho()
                && ClusterModel.QJ_SAISA_550_ES.getProfile().getTransport() == ClusterTransport.ZEEHO_SE_PLUS_TCP
                && !ClusterModel.matchesZeehoHuName("qj_moto_P2P_4410", "GZLH03-DC0D"));
        // ZXMOTO EYLink 纯封包：11 字节画面参数小端解析 + 对时/激活帧 + 心跳
        byte[] zxGeo = new byte[]{0x40, 0x03, (byte) 0xd0, 0x01, 0x00, 0x00, 0x00, 0x00, 30, (byte) 0x80, 0x1e};
        ClusterZxmotoFrames.Geometry zxg = ClusterZxmotoFrames.INSTANCE.parseGeometry(zxGeo, 60, 4000000);
        check("ZXMOTO 画面参数解析（竖屏兜底/小端读取）", zxg.getWidth() == 832 && zxg.getHeight() == 464
                && zxg.getFps() == 30 && zxg.getBitrate() == 7808000);
        check("ZXMOTO 对时/激活帧", ClusterZxmotoFrames.INSTANCE.messageFrame("{}").length == 12
                && ClusterZxmotoFrames.INSTANCE.messageFrame("{}")[0] == 0x45
                && ClusterZxmotoFrames.INSTANCE.messageFrame("{}")[1] == 0x59
                && ClusterZxmotoFrames.INSTANCE.ACTIVATE_JSON.contains("activate"));
        check("ZXMOTO 心跳识别", ClusterZxmotoFrames.INSTANCE.isHeartbeat("{\"ver\":1}".getBytes())
                && !ClusterZxmotoFrames.INSTANCE.isHeartbeat("{\"ok\":1}".getBytes()));
        byte[] zxDim = ClusterZxmotoFrames.INSTANCE.dimensions(4, 800, 400);
        check("ZXMOTO 尺寸帧 12 字节头+4", zxDim.length == 16 && zxDim[3] == 4);
        byte[] zxVid = ClusterZxmotoFrames.INSTANCE.video(new byte[]{0, 0, 0, 1, 0x65, 1, 2}, 7L);
        check("ZXMOTO 500RR 视频封包", zxVid.length > 0 && zxVid[0] == (byte) 0xaa && zxVid[3] == 0);

        // 云摩封包（AGPL 移植，字节布局守护）
        byte[] fh = ClusterYunmoFrames.INSTANCE.header(0xa0, 6, 40);
        check("云摩头 4×FE", (fh[0] & 0xff) == 0xfe && (fh[3] & 0xff) == 0xfe);
        check("云摩头类型/长度", (fh[4] & 0xff) == 0xa0 && fh[6] == 6);
        check("云摩头长度校验位", (fh[7] & 0xff) == ((fh[5] & 0xff) + (fh[6] & 0xff)));
        check("云摩帧同步识别", ClusterYunmoFrames.INSTANCE.magic(fh) && !ClusterYunmoFrames.INSTANCE.magic(new byte[]{1, 2, 3, 4, 5}));
        byte[] cmd = ClusterYunmoFrames.INSTANCE.simple(0xa0, 6);
        check("云摩短命令长度", cmd.length == 10);
        int cs = 0;
        for (int i = 4; i < cmd.length - 1; i++) cs += cmd[i] & 0xff;
        check("云摩短命令尾校验", (cmd[cmd.length - 1] & 0xff) == (cs & 0xff));
        byte[] le = new byte[8];
        ClusterYunmoFrames.INSTANCE.little(le, 0, 0x12345678L, 4);
        check("云摩小端写入", (le[0] & 0xff) == 0x78 && (le[3] & 0xff) == 0x12);
        check("云摩 JPEG 32 对齐帧长", ClusterYunmoFrames.INSTANCE.jpegFrameBytes(100) == 40 + 128);

        // 首驱控制帧（AGPL 移植，字节布局守护）
        check("首驱普通帧 tag=command^size", ClusterShouquFrames.INSTANCE.sqTag(0x20000, 16) == (0x20000 ^ 16));
        check("首驱特殊命令 tag 固定", ClusterShouquFrames.INSTANCE.sqTag(0x10011, 16) == 0x10516
                && ClusterShouquFrames.INSTANCE.sqTag(0x200e0, 16) == 0x200c0);
        check("首驱特殊命令 id 归零", ClusterShouquFrames.INSTANCE.forceZeroId(0x10011)
                && ClusterShouquFrames.INSTANCE.forceZeroId(0x20001)
                && !ClusterShouquFrames.INSTANCE.forceZeroId(0x70000000));
        byte[] sc = ClusterShouquFrames.INSTANCE.control(0x20000, 7, "hi", false);
        check("首驱控制帧长", sc.length == 18);
        java.nio.ByteBuffer sb = java.nio.ByteBuffer.wrap(sc).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check("首驱控制帧字段", sb.getInt() == 0x20000 && sb.getInt() == 18
                && sb.getInt() == (0x20000 ^ 18) && sb.getInt() == 7);
        byte[] scSq = ClusterShouquFrames.INSTANCE.control(0x10011, 9, null, true);
        java.nio.ByteBuffer sbSq = java.nio.ByteBuffer.wrap(scSq).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        sbSq.getInt(); sbSq.getInt();
        check("首驱 SQ 特殊 tag/id", sbSq.getInt() == 0x10516 && sbSq.getInt() == 0);
        byte[] media = new byte[12];
        java.nio.ByteBuffer mw = java.nio.ByteBuffer.wrap(media).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        mw.putShort((short) 1024); mw.putShort((short) 479); mw.putInt(8, 0);
        byte[] reply = ClusterShouquFrames.INSTANCE.pushMediaReply(media);
        check("首驱媒体协商回复", reply != null && reply.length == 9
                && java.nio.ByteBuffer.wrap(reply).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt() == 2);
        media[0] = 2; media[1] = 4;
        check("首驱媒体尺寸非1024拒绝", ClusterShouquFrames.INSTANCE.pushMediaReply(media) == null);

        // 凯越封包（AGPL 移植）
        byte[] kp = ClusterKoveFrames.INSTANCE.packet(6, 4).array();
        check("凯越包头 AA BB CC", (kp[0] & 0xff) == 0xaa && (kp[1] & 0xff) == 0xbb && (kp[2] & 0xff) == 0xcc);
        check("凯越包长字段", kp.length == 16 && java.nio.ByteBuffer.wrap(kp).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(8) == 4);
        byte[] kd = ClusterKoveFrames.INSTANCE.dimensions(4, 592, 800);
        check("凯越尺寸命令", kd.length == 16
                && java.nio.ByteBuffer.wrap(kd).order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(12) == 592);
        byte[] nal = new byte[]{0, 0, 0, 1, 0x65, 0x11, 0x22};
        byte[] kstream = ClusterKoveFrames.INSTANCE.packetize(nal, 99);
        check("凯越 NAL 封包", kstream.length == 12 + 8 + 3);
        check("凯越起始码识别", ClusterKoveFrames.INSTANCE.startLength(nal, 0) == 4
                && ClusterKoveFrames.INSTANCE.startLength(new byte[]{1, 2, 3}, 0) == 0);
        byte[] hard = ClusterKoveFrames.INSTANCE.hardVideoPacket(nal, 7);
        check("凯越 800X 硬汉整帧", hard.length == 12 + 4 + nal.length);

        // 通用 EasyConn 媒体协商
        byte[] ec = new byte[12];
        java.nio.ByteBuffer ecw = java.nio.ByteBuffer.wrap(ec).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ecw.putShort((short) 1025); ecw.putShort((short) 769); ecw.putInt(8, 0);
        byte[] ecr = ClusterEasyConnFrames.INSTANCE.captureReply(ec);
        check("EasyConn 协商回复", ecr != null && ecr.length == 9);
        java.nio.ByteBuffer ecrb = java.nio.ByteBuffer.wrap(ecr).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check("EasyConn 编码器默认值", ecrb.getInt() == 2);
        check("EasyConn 宽向下偶/高向上偶", java.lang.Short.toUnsignedInt(ecrb.getShort()) == 1024
                && java.lang.Short.toUnsignedInt(ecrb.getShort()) == 770);
        ec[0] = 100; ec[1] = 0;
        check("EasyConn 尺寸过小拒绝", ClusterEasyConnFrames.INSTANCE.captureReply(ec) == null);

        // v1.1.5：MTX 族 16 对齐协商
        byte[] ec16 = new byte[12];
        java.nio.ByteBuffer ec16w = java.nio.ByteBuffer.wrap(ec16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ec16w.putShort((short) 1603); ec16w.putShort((short) 737); ec16w.putInt(8, 0);
        byte[] a16 = ClusterEasyConnFrames.INSTANCE.captureReply(ec16, true);
        check("EasyConn align16 协商回复长度", a16 != null && a16.length == 9);
        java.nio.ByteBuffer a16b = java.nio.ByteBuffer.wrap(a16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check("EasyConn align16 宽向下取16", java.lang.Short.toUnsignedInt(a16b.getShort(4)) == 1600);
        check("EasyConn align16 高向下取16", java.lang.Short.toUnsignedInt(a16b.getShort(6)) == 736);
        // align16 允许高 >1080（≤1920 且总像素不超 1920×1080）
        byte[] ec16b = new byte[12];
        java.nio.ByteBuffer ec16bw = java.nio.ByteBuffer.wrap(ec16b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ec16bw.putShort((short) 1024); ec16bw.putShort((short) 1500); ec16bw.putInt(8, 0);
        check("EasyConn align16 允许高1500", ClusterEasyConnFrames.INSTANCE.captureReply(ec16b, true) != null);
        check("EasyConn 非align16 拒绝高1500", ClusterEasyConnFrames.INSTANCE.captureReply(ec16b, false) == null);
        // align16 总像素上限：1920×1500 超限
        java.nio.ByteBuffer.wrap(ec16b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(0, (short) 1920);
        check("EasyConn align16 总像素超限拒绝", ClusterEasyConnFrames.INSTANCE.captureReply(ec16b, true) == null);

        // v1.1.5：800X 旅行版 travel23 协商（8 字节，尺寸写回 16 对齐原值）
        byte[] tr = new byte[12];
        java.nio.ByteBuffer trw = java.nio.ByteBuffer.wrap(tr).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        trw.putShort((short) 1023); trw.putShort((short) 607); trw.putInt(8, 0);
        byte[] trr = ClusterEasyConnFrames.INSTANCE.travel23CaptureReply(tr);
        check("EasyConn travel23 回复8字节", trr != null && trr.length == 8);
        java.nio.ByteBuffer trrb = java.nio.ByteBuffer.wrap(trr).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check("EasyConn travel23 编码器位清零", trrb.getInt(0) == 0);
        check("EasyConn travel23 宽16对齐回显", java.lang.Short.toUnsignedInt(trrb.getShort(4)) == 1008);
        check("EasyConn travel23 高16对齐回显", java.lang.Short.toUnsignedInt(trrb.getShort(6)) == 592);

        // v1.1.5：NWT150 0x10040 ACK 判定
        check("NWT150 0x10040 需回ACK", ClusterEasyConnFrames.INSTANCE.isNwtClientInfoAck(true, 0x10040));
        check("NWT150 其他命令不回ACK", !ClusterEasyConnFrames.INSTANCE.isNwtClientInfoAck(true, 0x10041));
        check("非NWT150 0x10040 不回ACK", !ClusterEasyConnFrames.INSTANCE.isNwtClientInfoAck(false, 0x10040));

        // v1.1.5：800MT-X 时间同步回包（注入时钟避免时区依赖）
        byte[] tsReq = new byte[45];
        System.arraycopy("2030-01-02 03:04:05.000".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, tsReq, 16, 23);
        byte[] tsEcho = ClusterEasyConnFrames.INSTANCE.timeSyncReply(tsReq, 0L, t -> "1970-01-01 00:00:00.000");
        check("时间同步回包至少45字节", tsEcho.length >= 45);
        check("时间同步非测试年份原样回显", new String(tsEcho, 16, 10, java.nio.charset.StandardCharsets.UTF_8).equals("2030-01-02"));
        byte[] tsFixed = new byte[45];
        System.arraycopy("1970-01-01 00:00:00.000".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, tsFixed, 16, 23);
        byte[] tsNow = ClusterEasyConnFrames.INSTANCE.timeSyncReply(tsFixed, 0L, t -> "2026-12-16 01:00:00.000");
        check("时间同步1970年份用本地覆盖", new String(tsNow, 16, 10, java.nio.charset.StandardCharsets.UTF_8).equals("2026-12-16"));

        // v1.1.5：SR250GT 断线重连判定 + 命令汇总 key
        check("SR250GT 已送帧网络错可重连", ClusterEasyConnFrames.INSTANCE.shouldReopen(true, 1, true));
        check("SR250GT 未送帧不可重连", !ClusterEasyConnFrames.INSTANCE.shouldReopen(true, 0, true));
        check("SR250GT 非网络错不可重连", !ClusterEasyConnFrames.INSTANCE.shouldReopen(true, 1, false));
        check("非SR250GT 不可重连", !ClusterEasyConnFrames.INSTANCE.shouldReopen(false, 1, true));
        check("命令汇总 key 十六进制", ClusterEasyConnFrames.INSTANCE.commandKey(0x10040).equals("0x10040"));

        // 仪表热点 AP 网关挑选
        java.util.List<ClusterApPick.Candidate> aps = java.util.Arrays.asList(
                new ClusterApPick.Candidate("n1", "wlan0", "192.168.4.2", "192.168.4.1", "KY_ADV_1"),
                new ClusterApPick.Candidate("n2", "wlan1", "192.168.1.5", "192.168.1.1", "HomeWiFi"));
        check("AP 按固定网关选中",
                ClusterApPick.INSTANCE.pick(aps, "192.168.4.1", s -> true).getGateway().equals("192.168.4.1"));
        check("AP 网关不匹配选不到", ClusterApPick.INSTANCE.pick(aps, "192.168.13.1", s -> true) == null);
        check("AP 按 SSID 匹配", ClusterApPick.INSTANCE.pick(aps, null,
                s -> s.equals("KY_ADV_1")).getLocal().equals("192.168.4.2"));
        check("AP SSID 不匹配选不到", ClusterApPick.INSTANCE.pick(aps, null, s -> false) == null);
        java.util.List<ClusterApPick.Candidate> two = java.util.Arrays.asList(
                new ClusterApPick.Candidate("n1", "wlan0", "192.168.4.2", "192.168.4.1", "A"),
                new ClusterApPick.Candidate("n2", "wlan1", "192.168.4.3", "192.168.4.1", "A"));
        check("AP 多候选不猜", ClusterApPick.INSTANCE.pick(two, "192.168.4.1", s -> true) == null);
        // 设备区显隐：无设备但支持 AP 仍要显示（AP 行在此区块），两回调先后顺序不影响
        check("无设备但支持 AP 显示设备区", ClusterApPick.INSTANCE.sectionVisible(false, true));
        check("有设备显示设备区", ClusterApPick.INSTANCE.sectionVisible(true, false));
        check("无设备不支持 AP 收起设备区", !ClusterApPick.INSTANCE.sectionVisible(false, false));

        // 仪表预览框高度：横屏按宽度比例，竖屏必须被屏高上限夹住，否则撑爆设备列表
        check("预览框横屏按宽度比例", ClusterPreview.INSTANCE.boxHeight(1200, 1024, 600, 1272) == 703);
        check("预览框竖屏被屏高上限夹住", ClusterPreview.INSTANCE.boxHeight(1200, 480, 800, 1272)
                == (int) (1272 * ClusterPreview.MAX_BOX_HEIGHT_RATIO));
        check("预览框无尺寸兜底", ClusterPreview.INSTANCE.boxHeight(1200, 0, 0, 1272) == 1);
        // Surface 等比内接：横屏撑满宽、竖屏撑满高且宽度收缩，都不超过框
        int[] land = ClusterPreview.INSTANCE.layerSize(1200, 703, 1024, 600);
        check("预览Surface横屏撑满宽", land[0] >= 1199 && land[0] <= 1200 && land[1] >= 702 && land[1] <= 703);
        int[] port = ClusterPreview.INSTANCE.layerSize(1200, 534, 480, 800);
        check("预览Surface竖屏撑满高不超框", port[1] >= 532 && port[1] <= 534
                && port[0] >= 318 && port[0] <= 320 && port[0] <= 1200);
    }

    private static void testDropdownLayout() {
        // 长列表（36 型号 × 52dp ≈ 1900px）必须被限到屏高比例内并判定可滚动
        int cap = (int) (1272 * DropdownLayout.MAX_SCREEN_RATIO);
        check("下拉超长内容限高", DropdownLayout.INSTANCE.resolveHeight(1900, 1272) == cap);
        check("下拉超长内容需滚动", DropdownLayout.INSTANCE.needsScroll(1900, 1272));
        check("下拉短内容保持原高", DropdownLayout.INSTANCE.resolveHeight(300, 1272) == 300);
        check("下拉短内容不需滚动", !DropdownLayout.INSTANCE.needsScroll(300, 1272));
        check("下拉无尺寸兜底", DropdownLayout.INSTANCE.resolveHeight(0, 1272) == 1
                && !DropdownLayout.INSTANCE.needsScroll(300, 0));
        // 翻转：下方放不下且上方更大才翻
        check("下拉下方放不下翻到上方", DropdownLayout.INSTANCE.showAbove(600, 200, 800));
        check("下拉下方够不翻", !DropdownLayout.INSTANCE.showAbove(600, 900, 300));
        check("下拉上方也不够仍留下方", !DropdownLayout.INSTANCE.showAbove(600, 200, 150));
    }

    private static void testBrowserMediaKey() {
        // 网页 mediaSession 动作 → CarLife 硬键码（表 10.6-1，与 CarlifeTouch.KEY_MEDIA_* 一致）
        check("mediaSession play → 31", BrowserMediaKey.INSTANCE.actionToKey("play") == 31);
        check("mediaSession pause → 32", BrowserMediaKey.INSTANCE.actionToKey("pause") == 32);
        check("mediaSession next → 16", BrowserMediaKey.INSTANCE.actionToKey("nexttrack") == 16);
        check("mediaSession prev → 15", BrowserMediaKey.INSTANCE.actionToKey("previoustrack") == 15);
        check("mediaSession stop → 32", BrowserMediaKey.INSTANCE.actionToKey("stop") == 32);
        check("mediaSession playpause → 33（车机按 0x10026 判方向）",
                BrowserMediaKey.INSTANCE.actionToKey("playpause") == 33);
        check("未知 action → -1", BrowserMediaKey.INSTANCE.actionToKey("seekto") == -1);
        // MK 命令解析：只认已知键码，穿透防护
        check("解析 MK 31", BrowserMediaKey.INSTANCE.parse("MK 31") == 31);
        check("解析 MK 16", BrowserMediaKey.INSTANCE.parse("MK 16") == 16);
        check("解析 MK 33", BrowserMediaKey.INSTANCE.parse("MK 33") == 33);
        check("解析 SK 5000", BrowserMediaKey.INSTANCE.parseSeek("SK 5000") == 5000);
        check("SK 非本命令拒绝", BrowserMediaKey.INSTANCE.parseSeek("MK 5000") == -1);
        check("SK 负数拒绝", BrowserMediaKey.INSTANCE.parseSeek("SK -1") == -1);
        // 旧网页缓存发 Android KeyEvent 码，车机端翻译成 CarLife 硬键码
        check("旧缓存 MK 126 → 31", BrowserMediaKey.INSTANCE.parse("MK 126") == 31);
        check("旧缓存 MK 127 → 32", BrowserMediaKey.INSTANCE.parse("MK 127") == 32);
        check("旧缓存 MK 87 → 16", BrowserMediaKey.INSTANCE.parse("MK 87") == 16);
        check("旧缓存 MK 88 → 15", BrowserMediaKey.INSTANCE.parse("MK 88") == 15);
        check("旧缓存 MK 85 → 33", BrowserMediaKey.INSTANCE.parse("MK 85") == 33);
        check("解析非法键码拒绝", BrowserMediaKey.INSTANCE.parse("MK 999") == -1);
        check("硬键通道任意码拒绝", BrowserMediaKey.INSTANCE.parse("MK 14") == -1);
        check("解析非本命令拒绝", BrowserMediaKey.INSTANCE.parse("T 0 0.5 0.5") == -1);
        check("解析非数字拒绝", BrowserMediaKey.INSTANCE.parse("MK abc") == -1);
        check("校验合法键码", BrowserMediaKey.INSTANCE.valid(31)
                && BrowserMediaKey.INSTANCE.valid(33)
                && BrowserMediaKey.INSTANCE.valid(126)
                && !BrowserMediaKey.INSTANCE.valid(999));
        // 多页面媒体会话仲裁命令：与新页面握手/断连接管严格配对，避免拼错导致卡片/方控全丢。
        check("让出/接管命令不重复且非 MK/SK",
                !BrowserMediaKey.MEDIA_YIELD.equals(BrowserMediaKey.MEDIA_RECLAIM)
                && !BrowserMediaKey.MEDIA_YIELD.startsWith(BrowserMediaKey.CMD)
                && !BrowserMediaKey.MEDIA_RECLAIM.startsWith(BrowserMediaKey.SEEK_CMD)
                && !BrowserMediaKey.MEDIA_YIELD.equals("BYE")
                && !BrowserMediaKey.MEDIA_YIELD.equals("GO"));
        // 静音锚点重试退避须递增、首补足够快（无手势被 autoplay 拒时尽快补上）、末次不过长。
        int[] delays = BrowserMediaKey.INSTANCE.getAnchorRetryDelaysMs();
        check("锚点退避递增且首补 <1s、末次 <=4s", delays.length == 4
                && delays[0] > 0 && delays[0] < 1000
                && delays[1] > delays[0] && delays[2] > delays[1] && delays[3] > delays[2]
                && delays[3] <= 4000);
    }

    private static void pbStr(java.io.ByteArrayOutputStream out, int field, String s) {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Pb.writeVarint(out, ((field << 3) | 2L));
        Pb.writeVarint(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void pbInt(java.io.ByteArrayOutputStream out, int field, int v) {
        Pb.writeVarint(out, ((field << 3)));
        Pb.writeVarint(out, v);
    }

    private static void testCarlifeMediaInfo() {
        // 0x10035 CarlifeMediaInfo：歌名/歌手/专辑/封面/时长/播放模式
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        pbStr(o, 1, "netease");
        pbStr(o, 2, "Hong Kong (feat. 王菲)");
        pbStr(o, 3, "The Weeknd");
        pbStr(o, 4, "Starboy");
        pbStr(o, 5, new String(new byte[]{1, 2, 3}, java.nio.charset.StandardCharsets.ISO_8859_1));
        pbInt(o, 6, 233);
        pbInt(o, 7, 12);
        pbStr(o, 8, "song-1");
        pbInt(o, 9, 2);
        CarlifeMediaInfo info = CarlifeMediaInfo.parse(o.toByteArray());
        check("0x10035 媒体信息可解析", info != null);
        check("0x10035 歌名", info != null && "Hong Kong (feat. 王菲)".equals(info.getSong()));
        check("0x10035 歌手", info != null && "The Weeknd".equals(info.getArtist()));
        check("0x10035 专辑", info != null && "Starboy".equals(info.getAlbum()));
        check("0x10035 来源", info != null && "netease".equals(info.getSource()));
        check("0x10035 歌曲 ID", info != null && "song-1".equals(info.getSongId()));
        check("0x10035 时长秒", info != null && info.getDurationSec() == 233);
        check("0x10035 列表数", info != null && info.getPlaylistNum() == 12);
        check("0x10035 播放模式", info != null && info.getMode() == 2);
        check("0x10035 封面字节", info != null && info.getArt() != null
                && info.getArt().length == 3 && info.getArt()[2] == 3);
        check("0x10035 半截包拒绝", CarlifeMediaInfo.parse(new byte[]{0x0a, 0x05, 0x01}) == null);
        check("0x10035 空包拒绝", CarlifeMediaInfo.parse(new byte[0]) == null);

        // 0x10036 CarlifeMediaProgressBar：progressBar(ms)
        java.io.ByteArrayOutputStream p = new java.io.ByteArrayOutputStream();
        pbInt(p, 1, 12345);
        check("0x10036 进度毫秒", CarlifeMediaInfo.parseProgress(p.toByteArray()) == 12345);
        check("0x10036 半截 varint 拒绝", CarlifeMediaInfo.parseProgress(new byte[]{0x08}) == -1);
        check("0x10036 空包拒绝", CarlifeMediaInfo.parseProgress(new byte[0]) == -1);

        // 0x18028 音乐模块控制：moduleID=3，statusID=1 恢复 / 0 暂停
        check("0x18028 恢复播放 body = 0801120408031001",
                hex(Pb.moduleControl(java.util.Collections.singletonList(3), 1))
                        .equals("0801120408031001"));
        check("0x18028 暂停播放 body = 0801120408031000",
                hex(Pb.moduleControl(java.util.Collections.singletonList(3), 0))
                        .equals("0801120408031000"));
        check("0x30005 快进 body = 08b960",
                hex(Pb.mediaSeek(12345)).equals("08b960"));
    }

    private static void testClusterRtp() {
        final java.util.List<byte[]> out = new java.util.ArrayList<>();
        int[] seq = {0};
        byte[] frame = new byte[3000];
        for (int i = 0; i < frame.length; i++) frame[i] = (byte) (i & 0xff);
        ClusterProtocol.sendH264(frame, 1234, true, true, seq,
                p -> out.add(p.clone()));
        // 3000B / 1380 = 3 片，关键帧重复一遍 = 6 包
        check("H264 RTP 分片含关键帧重发", out.size() == 6);
        check("RTP 头 20B + 分片", out.get(0).length == 20 + 1380);
        check("RTP 首字节 0x90", (out.get(0)[0] & 0xff) == 0x90);
        check("RTP 末包标记 M 位", (out.get(2)[1] & 0x80) != 0);
        check("关键帧类型位", (out.get(0)[17] & 0x1f) == 0x11);
        check("序号连续", ((out.get(1)[2] & 0xff) << 8 | (out.get(1)[3] & 0xff)) == 1);

        ClusterProtocol.JpegRtp jpeg = new ClusterProtocol.JpegRtp(0x1234);
        java.util.List<byte[]> jo = new java.util.ArrayList<>();
        byte[] jf = new byte[3000];
        jf[0] = (byte) 0xff; jf[1] = (byte) 0xd8;
        jf[jf.length - 2] = (byte) 0xff; jf[jf.length - 1] = (byte) 0xd9;
        jpeg.sendFrame(jf, 99, p -> jo.add(p.clone()));
        check("JPEG RTP 分片", jo.size() == 3);
        check("JPEG 类型位 =1", jo.get(0)[17] == 1);
        boolean bad = false;
        try {
            jpeg.sendFrame(new byte[]{1, 2, 3}, 0, p -> {});
        } catch (Throwable t) {
            bad = true;
        }
        check("非 JPEG 被拒", bad);
    }

    private static void testClusterHeartbeat() {
        // 合法回包：0x85 0xcc / subtype 4 / p[7]=1 / p[16]=2 / counter 在 12..15
        byte[] reply = new byte[20];
        reply[0] = (byte) 0x85; reply[1] = (byte) 0xcc; reply[3] = 4;
        reply[7] = 1; reply[16] = 2;
        ClusterProtocol.put32Le(reply, 12, 7);
        check("心跳回包识别", ClusterProtocol.heartbeatReply(reply) == 7);
        byte[] bad = reply.clone();
        bad[1] = 0;
        check("伪回包被拒", ClusterProtocol.heartbeatReply(bad) < 0);

        byte[] convResp = new byte[24];
        System.arraycopy(reply, 0, convResp, 0, 20);
        convResp[3] = 5;
        ClusterProtocol.put32Le(convResp, 20, 3);
        check("七寸 conv 提取", ClusterProtocol.kcpConversation(convResp) == 3);
    }

    private static void testClusterPxc() {
        byte[] m = ClusterProtocol.pxcMessage(0x70000010, "{}");
        check("PXC 控制帧 16B+载荷", m.length == 18);
        java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(m);
        ClusterProtocol.PxcMessage got = ClusterProtocol.pxcRead(in);
        check("PXC 命令往返", got.getCommand() == 0x70000010);
        // payload 是 Kotlin data class 的 ByteArray 属性，Java 侧用反射按 getter 取。
        check("PXC 载荷往返", pxcPayload(got).equals("{}"));

        byte[] a = ClusterProtocol.aux(16, 42, new byte[]{1, 2});
        ClusterProtocol.PxcAux aux = ClusterProtocol.readAux(new java.io.ByteArrayInputStream(a));
        check("配套帧 token 往返", aux.getToken() == 42 && pxcPayload(aux).length() == 2);
        // 头里 size 字段用 ByteBuffer 小端读第二 short：0x2001 = 8193 > 8192 必须拒。
        byte[] badHead = new byte[8];
        badHead[2] = 1; badHead[3] = (byte) 0x20;
        boolean bad = false;
        try {
            ClusterProtocol.readAux(new java.io.ByteArrayInputStream(badHead));
        } catch (Throwable t) {
            bad = true;
        }
        check("坏头部被拒", bad);

        byte[] h264 = {0, 0, 0, 1, 0x65, 1, 2};
        check("Annex-B 原样保留", ClusterProtocol.annexB(h264).length == h264.length);
        byte[] avcc = {0, 0, 0, 3, 0x65, 1, 2};
        check("长度前缀转 Annex-B", ClusterProtocol.annexB(avcc).length == 7);
    }

    /** Kotlin 的 val ByteArray 在 Java 里生成 payload()，反射按名字调，避免签名差异。 */
    private static String pxcPayload(Object obj) {
        try {
            byte[] b = (byte[]) obj.getClass().getMethod("payload").invoke(obj);
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            try {
                byte[] b = (byte[]) obj.getClass().getMethod("getPayload").invoke(obj);
                return new String(b, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
                return "<none>";
            }
        }
    }



    /** 可信 HTTPS 的纯逻辑：不碰网络/证书存储，只测校验、解析、DER 与调度规则。 */
    private static void testPublicName() {
        // 证书分服务商保存：各用各的文件名，切换时不互相覆盖
        check("证书文件名 DuckDNS", PublicNamePolicy.INSTANCE.certKey(DnsProviderId.DUCKDNS).equals("duckdns"));
        check("证书文件名 dynv6", PublicNamePolicy.INSTANCE.certKey(DnsProviderId.DYNV6).equals("dynv6"));
        check("证书文件名无服务商兜底", PublicNamePolicy.INSTANCE.certKey(null).equals("default"));
        // IP 未变不重新登记
        check("首次登记（无历史 IP）", PublicNamePolicy.INSTANCE.needRepublish("", "192.168.1.5", false, 0L, 1000L));
        check("IP 变了要重登记", PublicNamePolicy.INSTANCE.needRepublish("192.168.1.4", "192.168.1.5", false, 1000L, 2000L));
        check("IP 没变不重登记", !PublicNamePolicy.INSTANCE.needRepublish("192.168.1.5", "192.168.1.5", false, 1000L, 2000L));
        check("强制重登记", PublicNamePolicy.INSTANCE.needRepublish("192.168.1.5", "192.168.1.5", true, 1000L, 2000L));
        check("定期重登记", PublicNamePolicy.INSTANCE.needRepublish("192.168.1.5", "192.168.1.5", false, 1000L,
                1000L + PublicNamePolicy.REPUBLISH_AFTER));
        check("无可用 IP 不登记", !PublicNamePolicy.INSTANCE.needRepublish("", "", true, 0L, 2000L));
        // 域名校验
        check("DuckDNS 完整域名合法", PublicNameRules.INSTANCE.nameValid(DnsProviderId.DUCKDNS, "myrelay.duckdns.org"));
        check("DuckDNS 只填名字不合法", !PublicNameRules.INSTANCE.nameValid(DnsProviderId.DUCKDNS, "myrelay"));
        check("DuckDNS 后缀错不合法", !PublicNameRules.INSTANCE.nameValid(DnsProviderId.DUCKDNS, "myrelay.dynv6.com"));
        check("dynv6 域名合法", PublicNameRules.INSTANCE.nameValid(DnsProviderId.DYNV6, "myrelay.dynv6.net"));
        check("域名带尾点不合法", !PublicNameRules.INSTANCE.nameValid(DnsProviderId.DYNV6, "myrelay.dynv6.net."));
        check("域名大写归一化为小写", PublicNameRules.INSTANCE.normalizeName("MyRelay.DuckDNS.ORG").equals("myrelay.duckdns.org"));
        // 两家服务商完全独立：各自官网地址正确，域名/Token 不再互相改写。
        check("DuckDNS 官网地址", DnsProviderId.DUCKDNS.getSite().equals("https://www.duckdns.org/"));
        check("dynv6 官网地址", DnsProviderId.DYNV6.getSite().equals("https://dynv6.com/"));
        check("DuckDNS 后缀", DnsProviderId.DUCKDNS.getSuffix().equals(".duckdns.org"));
        check("dynv6 后缀", DnsProviderId.DYNV6.getSuffix().equals(".dynv6.net"));
        check("dynv6 默认域名", ("carone" + DnsProviderId.DYNV6.getSuffix()).equals("carone.dynv6.net"));
        // Token 校验
        check("DuckDNS UUID Token 合法", PublicNameRules.INSTANCE.tokenValid(DnsProviderId.DUCKDNS, "a1b2c3d4-0000-0000-0000-000000000000"));
        check("DuckDNS 非 UUID Token 不合法", !PublicNameRules.INSTANCE.tokenValid(DnsProviderId.DUCKDNS, "not-a-uuid"));
        check("dynv6 Token 任意可打印字符合法", PublicNameRules.INSTANCE.tokenValid(DnsProviderId.DYNV6, "abc123_-.xyz"));
        check("Token 含空格不合法", !PublicNameRules.INSTANCE.tokenValid(DnsProviderId.DYNV6, "abc def"));

        // 配置完整性：只测不依赖 org.json 的部分（JDK 上 org.json 是 Android stub）。
        PublicNameConfig cfg = new PublicNameConfig(true, DnsProviderId.DUCKDNS,
                "myrelay.duckdns.org", "a1b2c3d4-0000-0000-0000-000000000000", true, AcmeEnvironment.PRODUCTION);
        check("完整配置 complete 为真", cfg.getComplete());
        PublicNameConfig noTerms = new PublicNameConfig(true, DnsProviderId.DUCKDNS,
                "myrelay.duckdns.org", "a1b2c3d4-0000-0000-0000-000000000000", false, AcmeEnvironment.PRODUCTION);
        check("未同意协议 complete 为假", !noTerms.getComplete());
        PublicNameConfig badName = new PublicNameConfig(true, DnsProviderId.DUCKDNS,
                "myrelay", "a1b2c3d4-0000-0000-0000-000000000000", true, AcmeEnvironment.PRODUCTION);
        check("域名不全 complete 为假", !badName.getComplete());
        check("Token 不出现在 toString", !cfg.toString().contains("a1b2c3d4"));

        // DER 编解码（base64url / 定长无符号）
        AcmeCrypto ac = AcmeCrypto.INSTANCE;
        check("base64url 无填充", !ac.base64Url("hello").contains("="));
        check("unsigned 定长 32 字节", ac.unsigned(java.math.BigInteger.ONE, 32).length == 32);
        check("unsigned 高位正确", ac.unsigned(java.math.BigInteger.ONE, 32)[31] == 1);
        check("base64url 可往返", java.util.Arrays.equals(
                java.util.Base64.getUrlDecoder().decode(ac.base64Url("abc")),
                "abc".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));

        // CSR 结构：extensionRequest 的 SET 下必须套两层 SEQUENCE
        // （Extensions = SEQUENCE OF Extension）。少了外层 SEQUENCE，Let's Encrypt
        // 的 Go x509 会在 SET 里读到 OID 标签，报 "sequence tag mismatch" 拒签。
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            byte[] csr = ac.csr("carone.duckdns.org", g.generateKeyPair());
            // extensionRequest OID 1.2.840.113549.1.9.14 的 DER 是 06 09 2A 86 48 86 F7 0D 01 09 0E；
            // 它后面紧跟的 SET(0x31) 必须再跟 SEQUENCE(0x30)>SEQUENCE(0x30)>OID(SAN)。
            check("CSR 非空", csr.length > 100);
            check("CSR 外层是 SEQUENCE", (csr[0] & 0xFF) == 0x30);
            int oidAt = indexOfSeq(csr, new int[]{0x06, 0x09, 0x2A, 0x86, 0x48, (0x86), (0xF7), 0x0D, 0x01, 0x09, 0x0E}, 0);
            check("CSR 含 extensionRequest OID", oidAt >= 0);
            if (oidAt >= 0) {
                int p = tlvEnd(csr, oidAt);          // OID 之后
                check("extensionRequest 值是 SET", (csr[p] & 0xFF) == 0x31);
                int q = tlvData(csr, p);             // SET 的内容起点
                check("SET 下是 SEQUENCE(Extensions)", (csr[q] & 0xFF) == 0x30);
                int r = tlvData(csr, q);             // Extensions 的内容起点
                check("Extensions 下是 SEQUENCE(Extension)", (csr[r] & 0xFF) == 0x30);
            }
        } catch (Throwable t) {
            check("CSR 生成成功", false);
        }

        // 地址卡入口优先级（Tesla > 可信 HTTPS 域名 > 局域网 IP）
        BrowserAddrPick.Pick p1 = BrowserAddrPick.INSTANCE.pick(
                true, "6.6.6.6", true, "carone.duckdns.org", "192.168.1.5", 5678, 5679);
        check("Tesla 开关优先于域名", p1.getUrl().equals("http://6.6.6.6:5678"));
        BrowserAddrPick.Pick p2 = BrowserAddrPick.INSTANCE.pick(
                false, "6.6.6.6", true, "carone.duckdns.org", "192.168.1.5", 5678, 5679);
        check("域名就绪显示 https", p2.getUrl().equals("https://carone.duckdns.org:5679"));
        BrowserAddrPick.Pick p3 = BrowserAddrPick.INSTANCE.pick(
                false, "6.6.6.6", false, "", "192.168.1.5", 5678, 5679);
        check("未就绪回落局域网 http", p3.getUrl().equals("http://192.168.1.5:5678"));
        BrowserAddrPick.Pick p4 = BrowserAddrPick.INSTANCE.pick(
                false, "6.6.6.6", true, "", "192.168.1.5", 5678, 5679);
        check("域名为空不显示 https", p4.getUrl().equals("http://192.168.1.5:5678"));
        // 登记 IP：显示与真实登记共用同一判据
        check("自动且 Tesla 开着登记 Tesla 地址", "6.6.6.6".equals(
                BrowserAddrPick.INSTANCE.registrationAddress(0, true, "6.6.6.6", "192.168.1.5")));
        check("自动且 Tesla 关着登记候选地址", "192.168.1.5".equals(
                BrowserAddrPick.INSTANCE.registrationAddress(0, false, "6.6.6.6", "192.168.1.5")));
        check("跟随 Tesla 无条件用 Tesla 地址", "6.6.6.6".equals(
                BrowserAddrPick.INSTANCE.registrationAddress(1, false, "6.6.6.6", "192.168.1.5")));
        // 「查看全部 N 个地址」：域名和 Tesla 地址各算一条
        check("纯局域网按候选数", BrowserAddrPick.INSTANCE.addressCount(2, false, false) == 2);
        check("域名就绪多算一条", BrowserAddrPick.INSTANCE.addressCount(2, true, false) == 3);
        check("Tesla 开着多算一条", BrowserAddrPick.INSTANCE.addressCount(2, false, true) == 3);
        check("域名加 Tesla 各算一条", BrowserAddrPick.INSTANCE.addressCount(1, true, true) == 3);

        // 调度规则
        check("私有地址 192.168 认出", PublicNamePolicy.INSTANCE.isPrivateIpv4("192.168.1.20"));
        check("私有地址 10.x 认出", PublicNamePolicy.INSTANCE.isPrivateIpv4("10.0.0.1"));
        check("公网地址不算", !PublicNamePolicy.INSTANCE.isPrivateIpv4("8.8.8.8"));
        check("热点地址优先", "10.0.0.1".equals(PublicNamePolicy.INSTANCE.chooseAddress(java.util.Arrays.asList(
                new AddressCandidate("192.168.1.2", false),
                new AddressCandidate("10.0.0.1", true)))));
        check("无热点取第一个候选而非字典序最小", "192.168.1.50".equals(PublicNamePolicy.INSTANCE.chooseAddress(java.util.Arrays.asList(
                new AddressCandidate("192.168.1.50", false),
                new AddressCandidate("192.168.1.2", false)))));
        // DDNS 只登记车机可见地址：VPN/P2P/移动网络不能混进来。
        java.util.List<LanAddresses.Entry> scanned = java.util.Arrays.asList(
                new LanAddresses.Entry("tun0", "172.19.0.1", LanAddresses.Kind.VPN, false),
                new LanAddresses.Entry("wlan0", "192.168.5.205", LanAddresses.Kind.WIFI, true),
                new LanAddresses.Entry("p2p0", "192.168.49.1", LanAddresses.Kind.P2P, false),
                new LanAddresses.Entry("rmnet0", "10.0.0.1", LanAddresses.Kind.CELLULAR, false),
                new LanAddresses.Entry("swlan0", "192.168.43.1", LanAddresses.Kind.HOTSPOT, false));
        java.util.List<AddressCandidate> carCands = PublicNamePolicy.INSTANCE.carCandidates(scanned);
        check("车机候选排除 VPN/P2P/移动网络", carCands.size() == 2);
        check("车机候选热点优先", "192.168.43.1".equals(PublicNamePolicy.INSTANCE.chooseAddress(carCands)));
        check("车机候选无热点取活跃 Wi-Fi", "192.168.5.205".equals(PublicNamePolicy.INSTANCE.chooseAddress(
                PublicNamePolicy.INSTANCE.carCandidates(java.util.Arrays.asList(
                        new LanAddresses.Entry("tun0", "172.19.0.1", LanAddresses.Kind.VPN, false),
                        new LanAddresses.Entry("wlan0", "192.168.5.205", LanAddresses.Kind.WIFI, true))))));
        check("退避 1/5/30 分钟", PublicNamePolicy.INSTANCE.backoff(1) == 60000L
                && PublicNamePolicy.INSTANCE.backoff(2) == 300000L && PublicNamePolicy.INSTANCE.backoff(3) == 1800000L);
        check("证书剩 8 天不必重申请", PublicNamePolicy.INSTANCE.orderDecision(
                java.util.Collections.emptyList(), System.currentTimeMillis() + 8 * 86400000L,
                false, System.currentTimeMillis()) instanceof PublicNamePolicy.OrderDecision.KeepCurrent);
        check("每天 3 单上限", PublicNamePolicy.INSTANCE.orderDecision(
                java.util.Arrays.asList(1L, 2L, 3L), null, true, 4L)
                instanceof PublicNamePolicy.OrderDecision.Wait);

        // DNS 报文构造 / 解析（自问自答）
        byte[] dnsQuery = DnsMessage.INSTANCE.query(0x1234, "_acme-challenge.myrelay.duckdns.org");
        check("DNS 查询包不超 512", dnsQuery.length > 12 && dnsQuery.length <= 512);
        check("DNS 查询头 ID 正确", ((dnsQuery[0] & 0xFF) << 8 | (dnsQuery[1] & 0xFF)) == 0x1234);
        check("乱报文解析返回 null", DnsMessage.INSTANCE.parse(new byte[4], 0x1234) == null);

        // DoH JSON 解析：data 里的 TXT 是带引号串，多段要拼接；非 data 键不能误取。
        java.util.List<String> doh = DohTxtAnswer.INSTANCE.parse(
                "{\"Status\":0,\"Answer\":[{\"name\":\"x\",\"type\":16,\"data\":\"\\\"abc123\\\"\"},"
                        + "{\"name\":\"x\",\"type\":16,\"data\":\"\\\"ab\\\" \\\"cd\\\"\"}]}");
        check("DoH 解析单段 TXT", doh.size() == 2 && doh.get(0).equals("abc123"));
        check("DoH 解析多段 TXT 拼接", doh.get(1).equals("abcd"));
        check("DoH 空 Answer", DohTxtAnswer.INSTANCE.parse("{\"Status\":3,\"Answer\":[]}").isEmpty());
        check("DoH 只认 data 键", DohTxtAnswer.INSTANCE.parse(
                "{\"name\":\"not-data\",\"data2\":\"\\\"wrong\\\"\"}").isEmpty());

        // 级联查询：权威查到值就不再走 DoH；权威无值则用 DoH 结果补上。
        java.util.List<TxtResult> goodAuth = java.util.Arrays.asList(
                new TxtResult.Answer(java.util.Arrays.asList("v1"), false));
        CascadingTxtLookup cascadeHit = new CascadingTxtLookup(
                (servers, name) -> goodAuth,
                (servers, name) -> java.util.Arrays.asList(
                        new TxtResult.Answer(java.util.Arrays.asList("fallback"), false)));
        check("级联：权威查到不兜底", cascadeHit.query(java.util.Arrays.asList("ns1"), "x").size() == 1);
        CascadingTxtLookup cascadeMiss = new CascadingTxtLookup(
                (servers, name) -> java.util.Arrays.asList(TxtResult.Unreachable.INSTANCE),
                (servers, name) -> java.util.Arrays.asList(
                        new TxtResult.Answer(java.util.Arrays.asList("fallback"), false)));
        java.util.List<TxtResult> cascaded = cascadeMiss.query(java.util.Arrays.asList("ns1"), "x");
        check("级联：权威不可达用 DoH 兜底", cascaded.size() == 2
                && ((TxtResult.Answer) cascaded.get(1)).getValues().contains("fallback"));

        // 关键回归：权威返回空 TXT（values=[""]，列表非空但内容是空串）也必须触发 DoH 兜底，
        // 否则「打开 VPN 才跑通」——空值挡住兜底，只有换了网络出口权威才回正确值。
        CascadingTxtLookup cascadeEmpty = new CascadingTxtLookup(
                (servers, name) -> java.util.Arrays.asList(
                        new TxtResult.Answer(java.util.Arrays.asList(""), false)),
                (servers, name) -> java.util.Arrays.asList(
                        new TxtResult.Answer(java.util.Arrays.asList("realvalue"), false)));
        java.util.List<TxtResult> emptied = cascadeEmpty.query(java.util.Arrays.asList("ns1"), "x");
        check("级联：权威空 TXT 也用 DoH 兜底", emptied.size() == 2
                && ((TxtResult.Answer) emptied.get(1)).getValues().contains("realvalue"));

        // DoH 多端点轮换：第一个端点不可达要自动换下一个。
        DohTxtLookup dohRotate = new DohTxtLookup(
                (req) -> req.getUrl().contains("dns.google")
                        ? new HttpResponse(500, java.util.Collections.emptyMap(), new byte[0])
                        : new HttpResponse(200, java.util.Collections.emptyMap(),
                                "{\"Answer\":[{\"type\":16,\"data\":\"\\\"ok\\\"\"}]}".getBytes("UTF-8")),
                java.util.Arrays.asList("https://dns.google/resolve", "https://cloudflare-dns.com/dns-query"), 64 * 1024);
        java.util.List<TxtResult> dohResults = dohRotate.query(java.util.Arrays.asList("ignored"), "x");
        check("DoH 首端点失败轮换到第二个", dohResults.size() == 1
                && dohResults.get(0) instanceof TxtResult.Answer
                && ((TxtResult.Answer) dohResults.get(0)).getValues().contains("ok"));
        // 国内必须优先：实测 dns.google 502、cloudflare 握手失败，
        // 只有阿里/腾讯能查到 TXT。国内端点必须排在境外端点之前。
        java.util.List<String> eps = DohTxtLookup.Companion.getDEFAULT_ENDPOINTS();
        check("DoH 国内端点优先", !eps.isEmpty()
                && eps.get(0).contains("alidns") && eps.get(1).contains("doh.pub")
                && eps.stream().anyMatch(u -> u.contains("dns.google")));

        // 设置页状态行短文案：长的压成关键词，短的/阶段原文原样留，绝不挤掉「状态」标题。
        check("状态行短文案-未生效", PublicNameStatusText.INSTANCE.brief(
                "DNS 未生效，暂用现有证书，稍后自动重试").equals("DNS 未生效"));
        check("状态行短文案-阶段去括号", PublicNameStatusText.INSTANCE.brief(
                "⑤ 正在等待 DNS 生效…（第 3 轮 / 20 秒 / 3 台有答复）")
                .equals("⑤ 正在等待 DNS 生效…"));
        check("状态行短文案-失败截断", PublicNameStatusText.INSTANCE.brief(
                "失败：provider-unreachable: HTTP 502, body: maintenance")
                .startsWith("失败 · "));
        check("状态行短文案-待配置", PublicNameStatusText.INSTANCE.brief(
                "未开启或设置不完整").equals("待配置"));
        check("状态行短文案-短的不动", PublicNameStatusText.INSTANCE.brief("已就绪").equals("已就绪"));
        // 切服务商域名迁移：dynv6 → DuckDNS 换后缀，来源不匹配/同服务商不乱改。
        check("切服务商域名迁移", PublicNameDomainMigration.INSTANCE.convert(
                "carone.dynv6.net", DnsProviderId.DYNV6, DnsProviderId.DUCKDNS)
                .equals("carone.duckdns.org"));
        check("切服务商域名迁移-同服务商不动", PublicNameDomainMigration.INSTANCE.convert(
                "carone.dynv6.net", DnsProviderId.DYNV6, DnsProviderId.DYNV6).isEmpty());
        check("切服务商域名迁移-来源不匹配不动", PublicNameDomainMigration.INSTANCE.convert(
                "example.com", DnsProviderId.DYNV6, DnsProviderId.DUCKDNS).isEmpty());
        // 登记域名失败重试：最多 3 次（第 1/2 次失败继续，第 3 次停）。
        check("登记重试最多3次", DdnsRetryPolicy.MAX_ATTEMPTS == 3
                && DdnsRetryPolicy.INSTANCE.shouldRetry(1) && DdnsRetryPolicy.INSTANCE.shouldRetry(2)
                && !DdnsRetryPolicy.INSTANCE.shouldRetry(3));

        // 第五步：超时判定必须在查询前完成，避免单轮 UDP(3s)+DoH(30s) 把上限顶穿。
        // 用假 lookup 计数：clock 一越过上限就抛 DNS_NOT_UPDATED，且不再多查一轮。
        final int[] queries = {0};
        final long[] fakeNow = {0L};
        TxtLookup counting = (servers, name) -> {
            queries[0]++;
            return java.util.Arrays.asList(new TxtResult.Answer(
                    java.util.Arrays.asList("other-value"), false));
        };
        TxtPropagation timed = new TxtPropagation(counting, ms -> { return null; },
                () -> { long v = fakeNow[0]; fakeNow[0] += TxtPropagation.LIMIT_MS; return v; },
                text -> { return null; }, () -> false);
        try {
            // start=clock() 拿 0，下一轮 clock() 直接跨过上限；不应再发起查询。
            fakeNow[0] = 0L;
            timed.await(java.util.Arrays.asList("ns1"), "x", "expected");
            check("第五步超时必须抛 dns-not-updated", false);
        } catch (Throwable f) {
            check("第五步超时必须抛 dns-not-updated",
                    f instanceof PublicNameFailure
                    && ((PublicNameFailure) f).getError() == PublicNameError.DNS_NOT_UPDATED
                    && queries[0] == 0);
        }
        check("第五步上限不超过 90 秒", TxtPropagation.LIMIT_MS <= 90_000L);

        // 取消：一进循环就检查，立刻抛 CANCELLED 且不发起任何 DNS 查询。
        final int[] cancelQueries = {0};
        TxtLookup noQuery = (servers, name) -> {
            cancelQueries[0]++;
            return java.util.Arrays.asList(TxtResult.NoAnswer.INSTANCE);
        };
        TxtPropagation canceled = new TxtPropagation(noQuery, ms -> { return null; }, () -> 0L,
                text -> { return null; }, () -> true);
        try {
            canceled.await(java.util.Arrays.asList("ns1"), "x", "expected");
            check("取消必须抛 cancelled", false);
        } catch (Throwable f) {
            check("取消必须抛 cancelled",
                    f instanceof PublicNameFailure
                    && ((PublicNameFailure) f).getError() == PublicNameError.CANCELLED
                    && cancelQueries[0] == 0);
        }

        // 进度回调：每轮查询前推一次，文案带轮次，界面不再定格。
        // lookup 第一次回空、第二次回期望值，await 正常结束（避免空 pause 造成死循环）。
        final java.util.List<String> progress = new java.util.ArrayList<>();
        final int[] progressRounds = {0};
        TxtLookup thenHit = (servers, name) -> {
            progressRounds[0]++;
            String v = progressRounds[0] >= 2 ? "expected" : "";
            return java.util.Arrays.asList(new TxtResult.Answer(
                    java.util.Arrays.asList(v), false));
        };
        TxtPropagation reporting = new TxtPropagation(thenHit, ms -> { return null; }, () -> 0L,
                text -> { progress.add(text); return null; }, () -> false);
        reporting.await(java.util.Arrays.asList("ns1"), "_acme-challenge.x", "expected");
        check("第五步每轮推进度且带轮次", progress.size() >= 2
                && progress.get(0).contains("第 1 轮") && progress.get(0).contains("⑤"));
    }

    /** 在字节数组里找一段字节序列，返回起始下标（只用于 CSR 结构断言）。 */
    private static int indexOfSeq(byte[] hay, int[] needle, int from) {
        outer:
        for (int i = from; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if ((hay[i + j] & 0xFF) != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** DER TLV 的内容起点（跳过 tag + length）。 */
    private static int tlvData(byte[] b, int at) {
        int p = at + 1;
        int first = b[p] & 0xFF;
        if (first < 0x80) return p + 1;
        int n = first & 0x7F;
        return p + 1 + n;
    }

    /** DER TLV 的结束位置（tag + length + content 之后）。 */
    private static int tlvEnd(byte[] b, int at) {
        int d = tlvData(b, at);
        int p = at + 1;
        int first = b[p] & 0xFF;
        int len;
        if (first < 0x80) {
            len = first;
        } else {
            int n = first & 0x7F;
            len = 0;
            for (int i = 0; i < n; i++) len = (len << 8) | (b[p + 1 + i] & 0xFF);
        }
        return d + len;
    }

    private static void check(String name, boolean ok) {        if (ok) {
            pass++;
            System.out.println("  [OK]   " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name);
        }
    }
}
