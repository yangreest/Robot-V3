package com.skydroid.insulatordetect.protocol;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * OTA 升级会话：按《控制模块协议》3.11~3.13 执行真实升级。
 *
 * <p>流程：0x0A 进入升级模式（可指定升级主控板或经主控板转发升级检测模块）→ 收到成功应答后
 * 用 0x0B 逐包下发固件（128B/包，末包补 0）→ 全部包确认后发 0x0C 退出升级模式并等待升级结果。
 *
 * <p>重试策略与 C++ 参考实现 Protocol/WHSDControlBoradProtocol.cpp 保持一致：
 * 进入阶段 1s 未应答重发；数据包 500ms 未收到 ACK 重发同一包；连续失败达到 {@link #MAX_RETRY}
 * 判定升级失败并发送 0x0C 退出 OTA。
 *
 * <p>本类不依赖 Android，可在任意线程调用；{@link Callback} 在调用线程（接收线程或定时器线程）
 * 触发，界面更新请由调用方切回主线程。
 */
public class OtaSession {

    /** 空闲 */
    public static final int STATE_IDLE = 0;
    /** 已发 0x0A，等待模块进入升级模式应答 */
    public static final int STATE_ENTERING = 1;
    /** 0x0B 逐包下发中 */
    public static final int STATE_SENDING = 2;
    /** 已发 0x0C，等待升级结果应答 */
    public static final int STATE_EXITING = 3;

    /** 进入阶段重发间隔（与 C++ 参考实现 Sleep(1000) 一致） */
    public static final long ENTER_RETRY_MS = 1000L;
    /** 单包 ACK 超时，超时重发同一包 */
    public static final long PACK_ACK_TIMEOUT_MS = 500L;
    /** 退出阶段等待升级结果超时 */
    public static final long EXIT_ACK_TIMEOUT_MS = 5000L;
    /** 连续失败上限：达到后判定升级失败并退出 OTA */
    public static final int MAX_RETRY = 6;

    /** 进度与结束回调 */
    public interface Callback {
        /**
         * 状态变化。
         * @param state      见 STATE_*
         * @param sentPacks  已确认包数（进入阶段为 0）
         * @param totalPacks 总包数
         * @param message    可直接展示的状态文案
         */
        void onProgress(int state, int sentPacks, int totalPacks, String message);

        /** 升级结束（成功、失败或被中止），此后会话不再回调 */
        void onFinished(boolean success, String message);
    }

    private final WHSDControlBoardProtocol.Sender sender;
    private final ScheduledExecutorService timer;

    private Callback callback;
    private byte[][] chunks = new byte[0][];
    private int target = WHSDControlBoardProtocol.OTA_TARGET_MAIN;
    private int index;
    private int errors;
    private volatile int state = STATE_IDLE;
    private ScheduledFuture<?> timeout;
    private volatile boolean released;

    public OtaSession(WHSDControlBoardProtocol.Sender sender) {
        this.sender = sender;
        this.timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "WHSD-OtaTimer");
                t.setDaemon(true);
                return t;
            }
        });
    }

    /** 是否有升级任务进行中 */
    public boolean isActive() {
        return state != STATE_IDLE;
    }

    /** 当前状态，见 STATE_* */
    public int getState() {
        return state;
    }

    /**
     * 启动升级：分包并发送 0x0A 进入升级模式指令。
     *
     * @param firmware 固件全文（本地文件字节）
     * @param target   升级目标，见 WHSDControlBoardProtocol.OTA_TARGET_*
     * @param cb       进度回调
     * @return false 表示已有任务进行中或参数非法，未启动
     */
    public synchronized boolean start(byte[] firmware, int target, Callback cb) {
        if (released || state != STATE_IDLE) {
            return false;
        }
        if (firmware == null || firmware.length == 0 || cb == null || sender == null) {
            return false;
        }
        int packLen = WHSDControlBoardProtocol.OTA_PACK_LEN;
        int total = (firmware.length + packLen - 1) / packLen;
        byte[][] packs = new byte[total][];
        for (int i = 0; i < total; i++) {
            int off = i * packLen;
            int n = Math.min(packLen, firmware.length - off);
            byte[] chunk = new byte[packLen]; // 末包不足以 0 填充
            System.arraycopy(firmware, off, chunk, 0, n);
            packs[i] = chunk;
        }
        this.chunks = packs;
        this.target = target;
        this.callback = cb;
        this.index = 0;
        this.errors = 0;
        this.state = STATE_ENTERING;
        sendEnter();
        return true;
    }

    /** 0x0A 进入升级模式应答：0 失败；1 成功（继续心跳）；2 成功（暂停心跳） */
    public synchronized void onEnterAck(int result) {
        if (state != STATE_ENTERING) {
            return;
        }
        if (result > 0) {
            index = 0;
            errors = 0;
            state = STATE_SENDING;
            sendPack();
        } else {
            // 模块未进入 OTA，无需再发 0x0C
            finish(false, "模块拒绝进入 OTA 模式（应答 0x00）");
        }
    }

    /** 0x0B 单包应答：result 0 失败 1 成功，packIndex 为模块确认的包序号（1-based） */
    public synchronized void onPackAck(int result, long packIndex) {
        if (state != STATE_SENDING) {
            return;
        }
        // 仅当序号与当前已发包一致才推进，避免旧/乱序应答误发下一包；失败或乱序等超时重发
        if (result <= 0 || packIndex != index + 1) {
            return;
        }
        cancelTimeout();
        errors = 0;
        index++;
        if (index >= chunks.length) {
            state = STATE_EXITING;
            send(WHSDControlBoardProtocol.exitOtaMode());
            notifyProgress("全部 " + chunks.length + " 包发送完成，等待升级结果…");
            scheduleTimeout(EXIT_ACK_TIMEOUT_MS, STATE_EXITING);
        } else {
            sendPack();
        }
    }

    /** 0x0C 退出升级模式应答：0 升级失败；1 升级成功 */
    public synchronized void onExitAck(int result) {
        if (state != STATE_EXITING) {
            return;
        }
        if (result == 1) {
            finish(true, "升级成功");
        } else {
            finish(false, "模块回报升级失败");
        }
    }

    /** 中止升级（如链路断开、用户取消）：发送 0x0C 退出 OTA 并以失败结束 */
    public synchronized void abort(String reason) {
        if (state == STATE_IDLE) {
            return;
        }
        cancelTimeout();
        state = STATE_IDLE;
        send(WHSDControlBoardProtocol.exitOtaMode());
        Callback cb = callback;
        callback = null;
        if (cb != null) {
            cb.onFinished(false, reason == null ? "升级已中止" : reason);
        }
    }

    /** 释放定时器线程（页面销毁时调用），调用后不可再启动 */
    public void release() {
        released = true;
        timer.shutdownNow();
    }

    // ==================== 内部实现 ====================

    private void sendEnter() {
        notifyProgress("请求进入 OTA 模式…");
        send(WHSDControlBoardProtocol.enterOtaMode(target));
        scheduleTimeout(ENTER_RETRY_MS, STATE_ENTERING);
    }

    private void sendPack() {
        send(WHSDControlBoardProtocol.buildOtaDataFrame(chunks.length, index + 1, chunks[index]));
        notifyProgress("发送 " + (index + 1) + "/" + chunks.length + " 包"
                + (errors > 0 ? "（重试 " + errors + "）" : ""));
        scheduleTimeout(PACK_ACK_TIMEOUT_MS, STATE_SENDING);
    }

    private void send(byte[] frame) {
        if (sender != null && frame != null) {
            sender.send(frame);
        }
    }

    private void scheduleTimeout(long delayMs, int expectedState) {
        cancelTimeout();
        timeout = timer.schedule(new Runnable() {
            @Override
            public void run() {
                onTimeout(expectedState);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void cancelTimeout() {
        if (timeout != null) {
            timeout.cancel(false);
            timeout = null;
        }
    }

    private synchronized void onTimeout(int expectedState) {
        if (released || state != expectedState) {
            return;
        }
        if (expectedState == STATE_ENTERING) {
            if (++errors >= MAX_RETRY) {
                fail("模块未应答进入 OTA 指令");
            } else {
                sendEnter();
            }
        } else if (expectedState == STATE_SENDING) {
            if (++errors >= MAX_RETRY) {
                fail("连续 " + MAX_RETRY + " 次未收到数据包应答");
            } else {
                sendPack();
            }
        } else if (expectedState == STATE_EXITING) {
            finish(false, "固件已发送完成，但未收到升级结果");
        }
    }

    /** 升级失败：退出 OTA 模式并结束 */
    private void fail(String message) {
        cancelTimeout();
        state = STATE_IDLE;
        send(WHSDControlBoardProtocol.exitOtaMode());
        Callback cb = callback;
        callback = null;
        if (cb != null) {
            cb.onFinished(false, message);
        }
    }

    private void finish(boolean success, String message) {
        cancelTimeout();
        state = STATE_IDLE;
        Callback cb = callback;
        callback = null;
        if (cb != null) {
            cb.onFinished(success, message);
        }
    }

    private void notifyProgress(String message) {
        Callback cb = callback;
        if (cb != null) {
            cb.onProgress(state, state == STATE_ENTERING ? 0 : index, chunks.length, message);
        }
    }
}
