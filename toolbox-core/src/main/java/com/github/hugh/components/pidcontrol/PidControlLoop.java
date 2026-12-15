package com.github.hugh.components.pidcontrol;


import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.hugh.components.stepcontrol.domain.StepConfig;
import com.github.hugh.components.stepcontrol.domain.StepResult;
import com.github.hugh.components.stepcontrol.domain.StepState;
import com.github.hugh.components.stepcontrol.enums.ActionDirection;
import com.github.hugh.components.stepcontrol.enums.StepReason;
import lombok.Getter;
import lombok.Setter;

import java.time.Duration;
import java.util.Objects;
/**
 * 工业级增量式 PID 闭环控制器（PID Control Loop）。
 *
 * <p>本控制器在完全复用步进控制体系基础对象（{@link StepConfig}、{@link StepResult}、
 * {@link StepReason}、{@link ActionDirection} 与 {@link StepState}）的前提下，提供完整的
 * 比例（P）- 积分（I）- 微分（D）连续闭环调节能力，适用于大惯性热工系统、高精度连续调功
 * （如 PWM / SSR / 0-10V 模拟量）以及高频软件系统自适应流控场景。</p>
 *
 * <p><b>核心算法与工程化特性：</b></p>
 * <ul>
 *   <li><b>增量式输出（天然抗饱和 Anti-Windup）：</b>直接基于 {@code currentOutput} 进行限幅增量累加，
 *   输出触及上下限后自动停止积分累积，避免传统位置式 PID 退出饱和区时的严重超调，同时支持手动反馈无扰切换。</li>
 *   <li><b>微分先行（Derivative-on-Measurement）：</b>微分项仅作用于过程变量 {@code PV} 的变化率，
 *   不直接对误差变化求导，避免业务层动态调整目标值 {@code SP} 时引发执行器输出突变（微分冲击）。</li>
 *   <li><b>一阶低通滤波（EMA）：</b>对 {@code PV} 的变化速率进行指数滑动平均滤波，有效抑制传感器高频噪声对 D 项的放大。</li>
 *   <li><b>真实采样间隔保护：</b>基于实际调用时间戳动态计算采样周期 {@code dt}（秒），并对极大/极小间隔做安全限幅，
 *   防止同毫秒调用除零异常或设备离线重连后的积分爆炸。</li>
 *   <li><b>多设备隔离自托管：</b>内置 Caffeine 状态缓存，支持无状态三参式生产调用与长离线设备自动驱逐防 OOM。</li>
 * </ul>
 */
@Getter
public class PidControlLoop {

    /**
     * 多租户/多设备 PID 运行态隔离缓存池（Key 为 {@code deviceId} 设备唯一标识）。
     *
     * <p>容量上限 500,000 台设备，超过 2 小时无数据上报自动过期释放，防止僵尸设备导致内存溢出。</p>
     */
    private static final Cache<String, PidState> STATE_CACHE = Caffeine.newBuilder()
            .maximumSize(500_000)
            .expireAfterAccess(Duration.ofHours(2))
            .build();

    /**
     * 默认比例增益兜底值（当 {@link StepConfig#getGain()} 为 {@code null} 或非正数时生效）。
     */
    private static final double DEFAULT_KP = 1.0;

    /**
     * 默认微分一阶低通滤波系数（取值范围 {@code (0, 1]}，{@code 0.3} 表示 30% 新测量速率权重 + 70% 历史平滑速率权重）。
     */
    private static final double DEFAULT_DERIVATIVE_ALPHA = 0.3;

    /**
     * 无法获取有效时间差时的默认采样周期（单位：秒）。
     */
    private static final double DEFAULT_DT_SECONDS = 1.0;

    /**
     * 允许参与微积分计算的最短采样间隔（单位：秒），防止高频调用导致 {@code dt} 过小引起微分项剧烈放大。
     */
    private static final double MIN_DT_SECONDS = 0.05;

    /**
     * 允许参与微积分计算的最长采样间隔（单位：秒），防止设备离线重连后 {@code dt} 过大引起积分项单步剧烈跳变。
     */
    private static final double MAX_DT_SECONDS = 60.0;

    /**
     * 复用的闭环基础控制参数配置（其中 {@link StepConfig#getGain()} 作为比例增益 {@code Kp}）。
     */
    private final StepConfig config;

    /**
     * 积分增益系数 {@code Ki}（决定消除系统稳态误差的速度，单位通常为 {@code 输出变化量 / (误差单位 · 秒)}）。
     */
    private final double ki;

    /**
     * 微分增益系数 {@code Kd}（决定对过程变量变化趋势的提前制动阻尼强度，单位通常为 {@code 输出变化量 · 秒 / 误差单位}）。
     */
    private final double kd;

    /**
     * 微分项低通滤波系数（取值范围 {@code (0, 1]}，数值越小对噪声越钝化，{@code 1.0} 表示不进行滤波）。
     */
    private final double derivativeFilterAlpha;

    /**
     * 实例模式绑定的 PID 运行时状态上下文。
     */
    private final PidState internalState;

    /**
     * PID 扩展运行态上下文。
     *
     * <p>通过组合复用 {@link StepState} 托管当前输出值、动作冷却时间戳与历史过程变量，
     * 并额外维护 PID 增量计算所需的上一周期误差、采样时间戳及平滑速率。</p>
     */
    @Getter
    @Setter
    public static class PidState {

        /**
         * 复用的基础步进状态对象（承载 {@code currentOutput}、{@code lastAdjustTimestamp}、{@code lastRecordedPV} 等核心字段）。
         */
        private final StepState baseState;

        /**
         * 上一次采样记录的控制误差（用于计算增量式比例项 {@code Kp * (e_k - e_{k-1})}）。
         */
        private Double lastError;

        /**
         * 上一次有效采样的系统时间戳（毫秒），用于准确计算两次样本间的真实时间差 {@code dt}；
         * 首次采样前为 {@code null}。
         */
        private Long lastSampleTimestamp;

        /**
         * 经过一阶低通滤波平滑后的过程变量变化速率（单位：{@code PV单位 / 秒}），用于计算增量式微分项。
         */
        private double filteredVelocity;

        /**
         * 构造初始 PID 运行态上下文。
         *
         * @param initialOutput 执行机构初始物理输出基准值（如 {@code 0.0} 代表 0% 功率或初始开度）
         */
        public PidState(double initialOutput) {
            this.baseState = new StepState(initialOutput);
            this.lastSampleTimestamp = null;
            this.filteredVelocity = 0.0;
        }

        /**
         * 获取执行机构当前维持的控制输出值。
         *
         * @return 当前输出值
         */
        public double getCurrentOutput() {
            return baseState.getCurrentOutput();
        }
    }

    /**
     * 实例模式构造函数（使用默认微分滤波系数）。
     *
     * @param config        复用的控制参数配置，不可为 {@code null}；其中 {@code gain} 字段作为比例增益 {@code Kp}
     * @param ki            积分增益系数，必须大于等于 {@code 0.0}
     * @param kd            微分增益系数，必须大于等于 {@code 0.0}
     * @param initialOutput 执行机构初始物理输出基准值
     * @throws NullPointerException     当 {@code config} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code ki < 0} 或 {@code kd < 0} 时抛出
     */
    public PidControlLoop(StepConfig config, double ki, double kd, double initialOutput) {
        this(config, ki, kd, DEFAULT_DERIVATIVE_ALPHA, new PidState(initialOutput));
    }

    /**
     * 外部恢复状态实例构造函数（适用于分布式场景从 Redis 或数据库反序列化恢复状态，使用默认微分滤波系数）。
     *
     * @param config 复用的控制参数配置，不可为 {@code null}
     * @param ki     积分增益系数，必须大于等于 {@code 0.0}
     * @param kd     微分增益系数，必须大于等于 {@code 0.0}
     * @param state  外部恢复的 PID 状态快照，不可为 {@code null}
     * @throws NullPointerException     当 {@code config} 或 {@code state} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code ki < 0} 或 {@code kd < 0} 时抛出
     */
    public PidControlLoop(StepConfig config, double ki, double kd, PidState state) {
        this(config, ki, kd, DEFAULT_DERIVATIVE_ALPHA, state);
    }

    /**
     * 全参数实例构造函数（支持自定义微分一阶低通滤波系数）。
     *
     * @param config                复用的控制参数配置，不可为 {@code null}
     * @param ki                    积分增益系数，必须大于等于 {@code 0.0}
     * @param kd                    微分增益系数，必须大于等于 {@code 0.0}
     * @param derivativeFilterAlpha 微分低通滤波系数，取值范围必须满足 {@code 0 < alpha <= 1.0}
     * @param state                 PID 运行时状态上下文，不可为 {@code null}
     * @throws NullPointerException     当 {@code config} 或 {@code state} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code ki < 0}、{@code kd < 0} 或 {@code derivativeFilterAlpha} 越界时抛出
     */
    public PidControlLoop(StepConfig config, double ki, double kd, double derivativeFilterAlpha, PidState state) {
        this.config = Objects.requireNonNull(config, "StepConfig 不能为空");
        if (ki < 0.0 || kd < 0.0) {
            throw new IllegalArgumentException("PID 积分增益 ki 与微分增益 kd 不能为负数");
        }
        if (derivativeFilterAlpha <= 0.0 || derivativeFilterAlpha > 1.0) {
            throw new IllegalArgumentException("微分滤波系数 derivativeFilterAlpha 必须在 (0, 1] 区间内");
        }
        this.ki = ki;
        this.kd = kd;
        this.derivativeFilterAlpha = derivativeFilterAlpha;
        this.internalState = Objects.requireNonNull(state, "PidState 不能为空");
    }

    /**
     * 获取指定设备的内部 PID 运行状态（专供监控、日志观测与单元测试断言使用）。
     *
     * @param deviceId 设备唯一标识符，不可为 {@code null}
     * @return 对应设备的 {@link PidState} 状态实例；若设备尚未初始化或已过期清理，则返回 {@code null}
     */
    public static PidState getInternalStateForMonitor(String deviceId) {
        return STATE_CACHE.getIfPresent(deviceId);
    }

    /**
     * 清理指定设备的内部缓存状态上下文（建议在设备下线、销毁或重置控制参数时调用）。
     *
     * @param deviceId 设备唯一标识符，不可为 {@code null}
     */
    public static void evictState(String deviceId) {
        STATE_CACHE.invalidate(deviceId);
    }

    /**
     * 极简静态计算入口（免传初始输出，自动使用系统当前时间）。
     *
     * <p>首次接入设备时，冷启动输出基准优先级为：{@link StepConfig} 的 {@code coldStartOutput}
     * （{@code getColdStartOutput()}），若未配置则默认取 {@code outputMin}（{@code getOutputMin()}）。</p>
     *
     * @param deviceId  设备唯一标识（用于状态隔离与历史样本记忆），不可为 {@code null}
     * @param currentPV 当前传感器测量到的过程变量值（Process Variable）
     * @param config    控制回路参数配置（{@code gain} 作为 {@code Kp}，未配置时默认 {@code 1.0}），不可为 {@code null}
     * @param ki        积分增益系数，必须大于等于 {@code 0.0}
     * @param kd        微分增益系数，必须大于等于 {@code 0.0}
     * @return 控制决策结果 {@link StepResult}
     */
    public static StepResult compute(String deviceId, double currentPV, StepConfig config, double ki, double kd) {
        double defaultBaseline = config.getColdStartOutput() != null
                ? config.getColdStartOutput()
                : config.getOutputMin();
        return compute(deviceId, currentPV, defaultBaseline, config, ki, kd, System.currentTimeMillis());
    }

    /**
     * 静态计算入口（支持指定首次冷启动初始输出，使用系统当前时间）。
     *
     * @param deviceId              设备唯一标识，不可为 {@code null}
     * @param currentPV             当前传感器测量值（Process Variable）
     * @param currentOutputIfAbsent 若设备首次接入缓存时的初始执行器输出值
     * @param config                控制回路参数配置，不可为 {@code null}
     * @param ki                    积分增益系数，必须大于等于 {@code 0.0}
     * @param kd                    微分增益系数，必须大于等于 {@code 0.0}
     * @return 控制决策结果 {@link StepResult}
     */
    public static StepResult compute(String deviceId, double currentPV, double currentOutputIfAbsent,
                                     StepConfig config, double ki, double kd) {
        return compute(deviceId, currentPV, currentOutputIfAbsent, config, ki, kd, System.currentTimeMillis());
    }

    /**
     * 静态计算入口（支持外部注入当前时间戳，适用于仿真回放与离线单元测试）。
     *
     * @param deviceId              设备唯一标识，不可为 {@code null}
     * @param currentPV             当前传感器测量值（Process Variable）
     * @param currentOutputIfAbsent 若设备首次接入缓存时的初始执行器输出值
     * @param config                控制回路参数配置，不可为 {@code null}
     * @param ki                    积分增益系数，必须大于等于 {@code 0.0}
     * @param kd                    微分增益系数，必须大于等于 {@code 0.0}
     * @param nowMs                 当前时间戳（毫秒）
     * @return 控制决策结果 {@link StepResult}
     */
    public static StepResult compute(String deviceId, double currentPV, double currentOutputIfAbsent,
                                     StepConfig config, double ki, double kd, long nowMs) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Objects.requireNonNull(config, "StepConfig 不能为空");
        PidState state = STATE_CACHE.get(deviceId, k -> new PidState(currentOutputIfAbsent));
        return compute(state, config, ki, kd, DEFAULT_DERIVATIVE_ALPHA, currentPV, nowMs);
    }

    /**
     * 实例对象直接计算（使用系统当前时间）。
     *
     * @param processVariable 当前测量到的过程变量值（Process Variable）
     * @return 控制决策结果 {@link StepResult}
     */
    public StepResult compute(double processVariable) {
        return compute(processVariable, System.currentTimeMillis());
    }

    /**
     * 实例对象直接计算（支持注入时间戳，适用于仿真与时间可控的单测场景）。
     *
     * @param processVariable 当前测量到的过程变量值（Process Variable）
     * @param nowMs           当前时间戳（毫秒）
     * @return 控制决策结果 {@link StepResult}
     */
    public StepResult compute(double processVariable, long nowMs) {
        return compute(this.internalState, this.config, this.ki, this.kd,
                this.derivativeFilterAlpha, processVariable, nowMs);
    }

    /**
     * 工业级增量式 PID 统一标准计算内核（线程安全）。
     *
     * <p>核心公式：{@code deltaU = deltaP + deltaI + deltaD}，其中比例项采用误差增量，
     * 积分项按真实时间差 {@code dt} 积分，微分项采用“微分先行 + 低通滤波”对测量值变化率求导。</p>
     *
     * @param state           PID 运行时状态上下文，不可为 {@code null}
     * @param config          复用的控制参数配置，不可为 {@code null}
     * @param ki              积分增益系数，必须大于等于 {@code 0.0}
     * @param kd              微分增益系数，必须大于等于 {@code 0.0}
     * @param derivativeAlpha 微分低通滤波系数，取值范围 {@code (0, 1]}
     * @param pv              当前实时过程变量值（Process Variable）
     * @param nowMs           当前系统时间戳（毫秒）
     * @return 本周期控制执行决策结果 {@link StepResult}
     * @throws NullPointerException     当 {@code state} 或 {@code config} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code ki < 0}、{@code kd < 0} 或 {@code derivativeAlpha} 越界时抛出
     */
    public static StepResult compute(PidState state, StepConfig config, double ki, double kd,
                                     double derivativeAlpha, double pv, long nowMs) {
        Objects.requireNonNull(state, "PidState 不能为空");
        Objects.requireNonNull(config, "StepConfig 不能为空");
        if (ki < 0.0 || kd < 0.0) {
            throw new IllegalArgumentException("PID 积分增益 ki 与微分增益 kd 不能为负数");
        }
        if (derivativeAlpha <= 0.0 || derivativeAlpha > 1.0) {
            throw new IllegalArgumentException("微分滤波系数 derivativeFilterAlpha 必须在 (0, 1] 区间内");
        }

        synchronized (state) {
            StepState base = state.getBaseState();

            // 1. 动作节流判断（Cooldown）：避免执行器在大滞后或惯性响应阶段频繁重复下发指令
            if (nowMs - base.getLastAdjustTimestamp() < config.getCooldownMs()) {
                return StepResult.skip(base.getCurrentOutput(), StepReason.COOLDOWN_ACTIVE);
            }

            // 2. 计算当前控制误差 e：
            // REVERSE（反作用，如加热/补光）：PV 低于 SP 时需要增大出力（SP - PV）
            // DIRECT （正作用，如制冷/泄压）：PV 高于 SP 时需要增大出力（PV - SP）
            double error = (config.getDirection() == ActionDirection.REVERSE)
                    ? (config.getSetPoint() - pv)
                    : (pv - config.getSetPoint());

            // 3. 计算真实采样间隔 dt（秒），并做最小/最大边界保护防止除零与积分爆炸
            double dtSeconds = DEFAULT_DT_SECONDS;
            boolean hasPreviousSample = state.getLastError() != null
                    && base.getLastRecordedPV() != null
                    && state.getLastSampleTimestamp() != null;
            if (hasPreviousSample) {
                long deltaMs = nowMs - state.getLastSampleTimestamp();
                if (deltaMs > 0L) {
                    dtSeconds = Math.max(MIN_DT_SECONDS, Math.min(MAX_DT_SECONDS, deltaMs / 1000.0));
                }
            }

            // 4. 微分先行与一阶低通滤波：追踪 PV 变化速率（无论是否在死区均保持速率跟踪连续，防止离开死区时产生突变）
            double prevVelocity = state.getFilteredVelocity();
            double currentFilteredVelocity = 0.0;
            if (hasPreviousSample) {
                double rawVelocity = (pv - base.getLastRecordedPV()) / dtSeconds;
                currentFilteredVelocity = derivativeAlpha * rawVelocity + (1.0 - derivativeAlpha) * prevVelocity;
            }

            // 5. 死区容差过滤（Deadband Filtering）：误差落入死区即维持当前输出，消除微调震荡与机械磨损
            if (Math.abs(error) <= config.getDeadBand()) {
                // 刷新采样基准（不改变输出与冷却时间戳），确保后续离开死区时 dt 与速率连续平滑
                state.setLastError(error);
                state.setLastSampleTimestamp(nowMs);
                state.setFilteredVelocity(currentFilteredVelocity);
                base.setLastRecordedPV(pv);
                return StepResult.skip(base.getCurrentOutput(), StepReason.WITHIN_DEAD_BAND);
            }

            // 6. 计算增量式 PID 输出步进量：delta = deltaP + deltaI + deltaD
            double kp = (config.getGain() != null && config.getGain() > 0.0) ? config.getGain() : DEFAULT_KP;
            double delta;
            if (!hasPreviousSample) {
                // 首次采样无历史基准，仅执行一次比例响应，避免无效微分/积分误动作
                delta = kp * error;
            } else {
                // 比例增量：对误差变化量做瞬时响应
                double deltaP = kp * (error - state.getLastError());
                // 积分增量：按实际采样时间累积稳态误差，消除静差
                double deltaI = ki * error * dtSeconds;
                // 微分先行增量：
                // - REVERSE（SP - PV）下，PV 上升加速度为正时需提前减弱出力刹车（符号 -1）
                // - DIRECT （PV - SP）下，PV 下降加速度为负时需提前减弱出力刹车（符号 +1）
                double directionSign = (config.getDirection() == ActionDirection.REVERSE) ? -1.0 : 1.0;
                double deltaD = directionSign * kd * (currentFilteredVelocity - prevVelocity);

                delta = deltaP + deltaI + deltaD;
            }

            // 7. 单步最大变化率限幅（Slew Rate Limiting），防止调节步长过大引发机械冲击
            double maxStep = config.getMaxStep();
            delta = Math.max(-maxStep, Math.min(maxStep, delta));

            // 8. 执行器极值硬约束与抗饱和计算（Output Clamping & Anti-Windup）
            double nextOutput = base.getCurrentOutput() + delta;
            nextOutput = Math.max(config.getOutputMin(), Math.min(config.getOutputMax(), nextOutput));

            // 更新测量采样基准
            state.setLastError(error);
            state.setLastSampleTimestamp(nowMs);
            state.setFilteredVelocity(currentFilteredVelocity);
            base.setLastRecordedPV(pv);

            // 9. 物理极限饱和拦截：若已达到输出极值且未产生有效位移，静默跳过并不占用冷却时间
            double actualDelta = nextOutput - base.getCurrentOutput();
            if (Double.compare(nextOutput, base.getCurrentOutput()) == 0) {
                return StepResult.skip(base.getCurrentOutput(), StepReason.OUTPUT_SATURATED);
            }

            // 10. 持久化本次有效输出与调节时间并下发执行指令
            base.setLastActionOutput(base.getCurrentOutput());
            base.setCurrentOutput(nextOutput);
            base.setLastAdjustTimestamp(nowMs);
            return StepResult.execute(nextOutput, actualDelta, StepReason.ADJUSTED_OK);
        }
    }

    /**
     * 获取当前实例控制器的输出值。
     *
     * @return 当前控制输出值
     */
    public double getCurrentOutput() {
        return this.internalState.getCurrentOutput();
    }

    /**
     * 同步外部执行器的真实物理反馈值（实现手自动无扰切换）。
     *
     * <p>例如在人工接管调整设备后回填真实开度，同时清零平滑速率缓存，避免下一周期产生伪微分冲击。</p>
     *
     * @param actualOutput 执行器当前的真实物理位置或输出开度
     */
    public void syncFeedback(double actualOutput) {
        synchronized (this.internalState) {
            this.internalState.getBaseState().setCurrentOutput(actualOutput);
            this.internalState.setFilteredVelocity(0.0);
        }
    }
}