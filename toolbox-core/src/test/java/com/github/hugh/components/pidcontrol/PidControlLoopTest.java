package com.github.hugh.components.pidcontrol;

import com.github.hugh.components.stepcontrol.domain.StepConfig;
import com.github.hugh.components.stepcontrol.domain.StepResult;
import com.github.hugh.components.stepcontrol.enums.ActionDirection;
import com.github.hugh.components.stepcontrol.enums.StepReason;
import org.junit.jupiter.api.*;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
/**
 * {@link PidControlLoop} 工业级增量式 PID 控制器 JUnit 5 单元测试。
 *
 * <p>编排顺序：
 * <ul>
 *     <li>Order 1~3（[业务入门]）：极简温控开关、指令映射与 10 步闭环可视化轨迹；</li>
 *     <li>Order 4~8（[API用法]）：由静态五参最简调用逐级过渡到实例模式与全参数/状态恢复调优；</li>
 *     <li>Order 9~13（[核心特性]）：覆盖控制方向、死区过滤、冷却节流、限幅抗饱和、微分先行与采样时间保护；</li>
 *     <li>Order 14~15（[工程健壮性]）：手自动无扰切换、状态缓存驱逐与非法参数防御校验。</li>
 * </ul>
 * </p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PidControlLoopTest {

    private static final double EPSILON = 1e-6;
    private final List<String> usedDeviceIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (String deviceId : usedDeviceIds) {
            PidControlLoop.evictState(deviceId);
        }
        usedDeviceIds.clear();
    }

    private String registerDevice(String deviceId) {
        usedDeviceIds.add(deviceId);
        PidControlLoop.evictState(deviceId);
        return deviceId;
    }

    /**
     * 构造基础 StepConfig 辅助方法。
     * 注：若 StepConfig 使用无参构造 + setter 而非 @Builder，可在此处统一替换。
     */
    private StepConfig buildConfig(double setPoint,
                                   double deadBand,
                                   Double gainKp,
                                   double maxStep,
                                   double outputMin,
                                   double outputMax,
                                   long cooldownMs,
                                   ActionDirection direction,
                                   Double coldStartOutput) {
        return StepConfig.builder()
                .setPoint(setPoint)
                .deadBand(deadBand)
                .gain(gainKp)
                .maxStep(maxStep)
                .outputMin(outputMin)
                .outputMax(outputMax)
                .cooldownMs(cooldownMs)
                .direction(direction)
                .coldStartOutput(coldStartOutput)
                .build();
    }

    // =========================================================================
    // 一、业务入门场景（Order 1 ~ 3）
    // =========================================================================

    @Test
    @Order(1)
    @DisplayName("01. [业务入门] 37.5°C 恒温开关控制：最少传参判断加热器开/关/保持")
    void test00_simpleHeater375OnOff() {
        String heaterId = registerDevice("heater-375-onoff");

        // 开发者最少配置：指定目标 37.5°C、死区、0(关)~1(开) 边界、步长、无冷却及加热方向(REVERSE)
        // gain(Kp) 不传默认 1.0，coldStartOutput 不传默认从 outputMin(0.0 关) 启动
        StepConfig config = StepConfig.builder()
                .setPoint(37.5)                     // 目标温度：37.5°C
                .deadBand(0.3)                      // 容差死区：37.2°C ~ 37.8°C 之间稳态保持
                .outputMin(0.0)                     // 0.0 代表关闭加热器
                .outputMax(1.0)                     // 1.0 代表开启加热器
                .maxStep(1.0)                       // 允许单步直接切换开关
                .cooldownMs(0L)                     // 立即响应（避免 Long 拆箱 NPE）
                .direction(ActionDirection.REVERSE) // 加热器为反作用：温度低于目标时开启
                .build();

        // 1) 当前 35.0°C（低于 37.5°C）-> 需要【开启加热器】
        StepResult r1 = PidControlLoop.compute(heaterId, 35.0, config, 0.0, 0.0);
        assertTrue(r1.isNeedAction());
        assertEquals(1.0, r1.getNewOutput(), EPSILON); // > 0：开加热器

        // 2) 升温到 37.4°C（进入 37.5±0.3°C 死区）-> 【保持现状】不频繁动作
        StepResult r2 = PidControlLoop.compute(heaterId, 37.4, config, 0.0, 0.0);
        assertFalse(r2.isNeedAction());
        assertTrue(r2.isWithinDeadBand());
        assertEquals(1.0, r2.getNewOutput(), EPSILON); // 维持开启

        // 3) 惯性超温到 38.6°C（高于 37.5+0.3°C）-> 需要【关闭加热器】
        StepResult r3 = PidControlLoop.compute(heaterId, 38.6, config, 0.0, 0.0);
        assertTrue(r3.isNeedAction());
        assertEquals(0.0, r3.getNewOutput(), EPSILON); // == 0：关加热器

        // 4) 继续偏高到 39.0°C（加热器本就处于关闭状态 0.0）-> 【无需重复下发关闭指令】
        StepResult r4 = PidControlLoop.compute(heaterId, 39.0, config, 0.0, 0.0);
        assertFalse(r4.isNeedAction());
        assertTrue(r4.isSaturated());
        assertEquals(0.0, r4.getNewOutput(), EPSILON);

        // 5) 降温回落到 36.5°C -> 需要【重新开启加热器】
        StepResult r5 = PidControlLoop.compute(heaterId, 36.5, config, 0.0, 0.0);
        assertTrue(r5.isNeedAction());
        assertEquals(1.0, r5.getNewOutput(), EPSILON); // > 0：重新开加热器
    }

    @Test
    @Order(2)
    @DisplayName("02. [业务入门] 37.5°C 加热功率控制：StepResult 直接映射硬件指令（开/关/保持）")
    void test00_simpleHeater375CommandMapping() {
        String heaterId = registerDevice("heater-375-power");

        // 0 ~ 100 代表加热功率百分比（0% = 关，>0% = 开）；gain(Kp) 未传默认 1.0，coldStartOutput 未传默认取 outputMin(0.0)
        StepConfig config = StepConfig.builder()
                .setPoint(37.5)                     // 目标温度：37.5°C
                .deadBand(0.3)                      // 容差死区：±0.3°C（37.2°C ~ 37.8°C 之间保持现状，不触发调节）
                .outputMin(0.0)                     // 输出下限：0.0% 代表关闭加热器
                .outputMax(100.0)                   // 输出上限：100.0% 代表满功率加热（>0% 视为开启）
                .maxStep(100.0)                     // 单步最大步长：允许单次调节直接跨越 0% ~ 100% 全量程
                .cooldownMs(0L)                     // 冷却节流时间：0ms 表示每次采样均立即响应（同时避免 Long 拆箱 NPE）
                .direction(ActionDirection.REVERSE) // 作用方向：反作用（加热场景下，当前温度低于目标值时增大输出）
                .build();

        // 1) 低温 32.0°C -> 返回：开加热器
        StepResult coldResult = PidControlLoop.compute(heaterId, 32.0, config, 0.2, 0.0);
        assertEquals("TURN_ON", resolveHeaterAction(coldResult));
        assertTrue(coldResult.getNewOutput() > 0.0);

        // 2) 达标 37.5°C -> 返回：保持现状
        StepResult okResult = PidControlLoop.compute(heaterId, 37.5, config, 0.2, 0.0);
        assertEquals("HOLD", resolveHeaterAction(okResult));

        // 3) 高温 45.0°C -> 返回：关加热器
        StepResult hotResult = PidControlLoop.compute(heaterId, 45.0, config, 0.2, 0.0);
        assertEquals("TURN_OFF", resolveHeaterAction(hotResult));
        assertEquals(0.0, hotResult.getNewOutput(), EPSILON);
    }

    /**
     * 业务层极简动作解析示例：将 StepResult 翻译为硬件执行指令（开 / 关 / 保持）。
     */
    private String resolveHeaterAction(StepResult result) {
        if (!result.isNeedAction()) {
            return "HOLD";     // 保持当前加热状态，无需下发指令
        }
        return result.getNewOutput() > 0.0
                ? "TURN_ON"    // 开启加热器（连续调功时取 result.getNewOutput() 作为功率）
                : "TURN_OFF";  // 关闭加热器
    }

    @Test
    @Order(3)
    @DisplayName("03. [业务入门] 10步恒温闭环轨迹：升温减载 -> 达标关停 -> 降温重启 -> 死区稳态维持")
    void test00_tenStepLifecycleVisualization() {
        String heaterId = registerDevice("heater-375-10steps");

        double setPoint = 37.5;
        double deadBand = 0.3; // 稳态死区：[37.2°C, 37.8°C]
        StepConfig config = StepConfig.builder()
                .setPoint(setPoint)                 // 目标温度：37.5°C
                .deadBand(deadBand)                 // 容差死区：±0.3°C（37.2°C ~ 37.8°C 之间稳态保持，不触发调节）
                .gain(5.0)                          // 比例系数 Kp：5.0（误差每偏离 1°C，比例输出约变化 5%）
                .outputMin(0.0)                     // 输出下限：0.0% 代表关闭加热器
                .outputMax(100.0)                   // 输出上限：100.0% 代表满功率加热
                .maxStep(50.0)                      // 单步最大步长：限制单次调节幅度不超过 50%，防止输出剧烈跳变
                .cooldownMs(0L)                     // 冷却节流时间：0ms 表示每次采样均立即响应（无冷却间隔限制）
                .direction(ActionDirection.REVERSE) // 作用方向：反作用（加热场景下，当前温度低于目标值时增大输出）
                .coldStartOutput(0.0)               // 冷启动初始输出：首次运行且无缓存状态时，从 0.0%（关闭状态）起步
                .build();

        double ki = 2.0;
        double kd = 1.0;

        // 模拟 10 次每秒采样的真实温度轨迹
        double[] temperatures = {
                32.0, // Step 1:  低温启动 -> 开启加热 (27.50%)
                35.0, // Step 2:  快速升温 -> 自动减小功率防超调 (16.60%)
                36.8, // Step 3:  逼近目标 -> 低功率微调升温 (8.73%)
                38.4, // Step 4:  达到并略超温 -> 关闭加热 (0.00%, TURN_OFF)
                38.5, // Step 5:  余热惯性仍偏高 -> 已关闭状态静默跳过 (OUTPUT_SATURATED, HOLD)
                37.0, // Step 6:  散热跌破死区下限(37.2°C) -> 重新开启加热 (TURN_ON)
                36.5, // Step 7:  继续偏冷 -> 加大加热功率 (TURN_ON)
                37.3, // Step 8:  回温进入死区 -> 维持当前功率 (WITHIN_DEAD_BAND, HOLD)
                37.5, // Step 9:  精准达标 -> 维持当前功率 (HOLD)
                37.4  // Step 10: 死区内微幅波动 -> 持续维持不频繁动作 (HOLD)
        };
        String[] stageNotes = {
                "低温启动，开启加热",
                "温度上升，提前减载防超调",
                "逼近目标，低功率微调升温",
                "达到并略超温，停止加热",
                "余热偏高且已关停，静默保持",
                "温度跌破死区，重新开启加热",
                "继续降温，加大加热功率",
                "回温进入死区，维持当前功率",
                "稳定在目标值，持续维持",
                "死区内微幅波动，保持稳态"
        };

        List<StepResult> results = new ArrayList<>(temperatures.length);

        System.out.println("================ 10次PID恒温闭环控制全流程轨迹 ================");
        System.out.printf("目标温度: %.1f°C | 死区: ±%.1f°C ([%.1f, %.1f]°C) | Kp=%.1f, Ki=%.1f, Kd=%.1f%n",
                setPoint, deadBand, setPoint - deadBand, setPoint + deadBand, config.getGain(), ki, kd);
        System.out.println("Step | 时间(s) | 当前温度  | 误差(Err) | 调节增量  | 输出功率  | 硬件指令 | 状态原因");
        System.out.println("-----+---------+----------+-----------+----------+----------+----------+------------------------");

        for (int i = 0; i < temperatures.length; i++) {
            long nowMs = (i + 1) * 1_000L; // 固定 1s 采样间隔，确保轨迹可复现
            double pv = temperatures[i];
            double error = setPoint - pv;

            StepResult result = PidControlLoop.compute(heaterId, pv, 0.0, config, ki, kd, nowMs);
            results.add(result);

            System.out.printf("  %02d |     %2ds |  %6.2f°C |  %+6.2f°C | %+7.2f%% |  %6.2f%% | %-8s | %-17s (%s)%n",
                    i + 1,
                    i + 1,
                    pv,
                    error,
                    result.getDelta(),
                    result.getNewOutput(),
                    resolveHeaterAction(result),
                    result.getReason(),
                    stageNotes[i]);
        }
        System.out.println("=================================================================");

        // 1~3 步：升温过程 -> 保持开启，功率随逼近目标逐步收敛（27.5% -> 16.6% -> 8.73%）
        assertEquals("TURN_ON", resolveHeaterAction(results.get(0)));
        assertEquals(27.5, results.get(0).getNewOutput(), EPSILON);

        assertEquals("TURN_ON", resolveHeaterAction(results.get(1)));
        assertEquals(16.6, results.get(1).getNewOutput(), EPSILON);

        assertEquals("TURN_ON", resolveHeaterAction(results.get(2)));
        assertEquals(8.73, results.get(2).getNewOutput(), EPSILON);

        // 4 步：达到/超温 -> 停止加热（输出归零）
        assertTrue(results.get(3).isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, results.get(3).getReason());
        assertEquals("TURN_OFF", resolveHeaterAction(results.get(3)));
        assertEquals(0.0, results.get(3).getNewOutput(), EPSILON);

        // 5 步：持续偏高且已处于 0.0 -> 饱和拦截，不重复下发指令
        assertFalse(results.get(4).isNeedAction());
        assertTrue(results.get(4).isSaturated());
        assertEquals(StepReason.OUTPUT_SATURATED, results.get(4).getReason());
        assertEquals("HOLD", resolveHeaterAction(results.get(4)));
        assertEquals(0.0, results.get(4).getNewOutput(), EPSILON);

        // 6~7 步：温度下降跌破死区 -> 重新开启，并在继续降温时增大功率
        assertTrue(results.get(5).isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, results.get(5).getReason());
        assertEquals("TURN_ON", resolveHeaterAction(results.get(5)));
        assertTrue(results.get(5).getNewOutput() > 0.0);

        assertTrue(results.get(6).isNeedAction());
        assertEquals("TURN_ON", resolveHeaterAction(results.get(6)));
        assertTrue(results.get(6).getNewOutput() > results.get(5).getNewOutput());

        // 8~10 步：回到死区 -> 连续维持稳态输出，不频繁调节
        double steadyOutput = results.get(6).getNewOutput();
        for (int i = 7; i <= 9; i++) {
            StepResult holdResult = results.get(i);
            assertFalse(holdResult.isNeedAction());
            assertTrue(holdResult.isWithinDeadBand());
            assertEquals(StepReason.WITHIN_DEAD_BAND, holdResult.getReason());
            assertEquals("HOLD", resolveHeaterAction(holdResult));
            assertEquals(0.0, holdResult.getDelta(), EPSILON);
            assertEquals(steadyOutput, holdResult.getNewOutput(), EPSILON);
        }
    }

    // =========================================================================
    // 二、API 常用调用方式：由最简传参过渡到全参调优（Order 4 ~ 8）
    // =========================================================================

    @Test
    @Order(4)
    @DisplayName("04. [API用法-最简静态] 五参静态调用：免传初始输出与时间戳，自动使用冷启动基准")
    void test01_simplestStaticCompute() {
        String deviceId = registerDevice("pid-simple-01");
        // 加热目标 100℃，死区 1℃，Kp=1.0，单步上限 50，输出 0~100%，冷启动基准 10%
        StepConfig config = buildConfig(100.0, 1.0, 1.0, 50.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, 10.0);

        // 最简传参：deviceId, currentPV, config, ki, kd
        StepResult result = PidControlLoop.compute(deviceId, 80.0, config, 0.2, 0.5);

        // 首次采样仅执行比例响应：error = 100 - 80 = 20，delta = 1.0 * 20 = 20，输出 = 10 + 20 = 30
        assertTrue(result.isNeedAction());
        assertFalse(result.isSkipped());
        assertEquals(StepReason.ADJUSTED_OK, result.getReason());
        assertEquals(30.0, result.getNewOutput(), EPSILON);
        assertEquals(20.0, result.getDelta(), EPSILON);

        // 验证状态已自动托管进内部缓存
        PidControlLoop.PidState state = PidControlLoop.getInternalStateForMonitor(deviceId);
        assertNotNull(state);
        assertEquals(30.0, state.getCurrentOutput(), EPSILON);
    }

    @Test
    @Order(5)
    @DisplayName("05. [API用法-静态基准] 指定首次冷启动输出基准 + 自动时间戳连续调节")
    void test02_staticComputeWithInitialOutput() {
        String deviceId = registerDevice("pid-static-init-02");
        StepConfig config = buildConfig(100.0, 0.5, 0.8, 40.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);

        // 第 1 次调用：若缓存不存在则以 20.0 作为初始输出基准；error = 25，delta = 0.8 * 25 = 20 -> 40.0
        StepResult r1 = PidControlLoop.compute(deviceId, 75.0, 20.0, config, 0.1, 0.5);
        assertTrue(r1.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r1.getReason());
        assertEquals(40.0, r1.getNewOutput(), EPSILON);

        // 第 2 次调用：忽略 currentOutputIfAbsent(999.0)，基于已缓存状态 40.0 继续增量控制
        StepResult r2 = PidControlLoop.compute(deviceId, 85.0, 999.0, config, 0.1, 0.5);
        assertTrue(r2.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r2.getReason());
        assertNotEquals(999.0, r2.getNewOutput());
    }

    @Test
    @Order(6)
    @DisplayName("06. [API用法-仿真时钟] 注入可控时间戳 nowMs，精确验证 P + I + D 增量计算")
    void test03_staticComputeWithTimestamp() {
        String deviceId = registerDevice("pid-static-time-03");
        StepConfig config = buildConfig(100.0, 1.0, 0.5, 50.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);
        double ki = 0.1;
        double kd = 2.0; // 默认滤波系数 alpha = 0.3

        // Step 1 (t = 10_000ms, PV = 60): error = 40, delta = 0.5 * 40 = 20 -> output = 20
        StepResult r1 = PidControlLoop.compute(deviceId, 60.0, 0.0, config, ki, kd, 10_000L);
        assertTrue(r1.isNeedAction());
        assertEquals(20.0, r1.getNewOutput(), EPSILON);

        // Step 2 (t = 12_000ms, dt = 2.0s, PV = 70):
        // error = 30, rawVelocity = (70 - 60) / 2.0 = 5.0
        // filteredVelocity = 0.3 * 5.0 + 0.7 * 0.0 = 1.5
        // deltaP = 0.5 * (30 - 40) = -5.0
        // deltaI = 0.1 * 30 * 2.0 = +6.0
        // deltaD = (-1) * 2.0 * (1.5 - 0.0) = -3.0
        // delta = -5.0 + 6.0 - 3.0 = -2.0 -> output = 20.0 - 2.0 = 18.0
        StepResult r2 = PidControlLoop.compute(deviceId, 70.0, 0.0, config, ki, kd, 12_000L);
        assertTrue(r2.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r2.getReason());
        assertEquals(-2.0, r2.getDelta(), EPSILON);
        assertEquals(18.0, r2.getNewOutput(), EPSILON);
    }

    @Test
    @Order(7)
    @DisplayName("07. [API用法-实例模式] 创建独立 PidControlLoop 实例进行面向对象闭环调节")
    void test04_instanceModeDefaultAlpha() {
        StepConfig config = buildConfig(50.0, 0.5, 1.0, 30.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop loop = new PidControlLoop(config, 0.2, 0.5, 10.0);

        // 首次调用（支持直接 loop.compute(40.0) 或注入时间戳）
        StepResult r1 = loop.compute(40.0, 10_000L);
        assertTrue(r1.isNeedAction());
        assertEquals(20.0, r1.getNewOutput(), EPSILON);
        assertEquals(20.0, loop.getCurrentOutput(), EPSILON);

        // 第 2 次调用（t = 11_000ms, dt = 1s, PV = 45）
        // error = 5, rawV = 5, filteredV = 0.3 * 5 = 1.5
        // dP = 1.0 * (5 - 10) = -5, dI = 0.2 * 5 * 1 = +1, dD = -0.5 * 1.5 = -0.75 -> delta = -4.75
        StepResult r2 = loop.compute(45.0, 11_000L);
        assertTrue(r2.isNeedAction());
        assertEquals(15.25, r2.getNewOutput(), EPSILON);
        assertEquals(15.25, loop.getCurrentOutput(), EPSILON);
    }

    @Test
    @Order(8)
    @DisplayName("08. [API用法-全参调优] 自定义微分滤波系数 alpha 与外部恢复 PidState 断点续控")
    void test05_fullConfigurableParametersAndRestoredState() {
        // 1) 全量调参 StepConfig（目标值、死区、Kp、单步限幅、上下限、冷却时间、正反作用、冷启动基准）
        StepConfig fullConfig = buildConfig(
                80.0,                    // setPoint
                0.5,                     // deadBand
                1.2,                     // gain (Kp)
                25.0,                    // maxStep
                5.0,                     // outputMin
                95.0,                    // outputMax
                1_000L,                  // cooldownMs
                ActionDirection.REVERSE, // direction
                15.0                     // coldStartOutput
        );

        // 2) 模拟从 Redis/DB 恢复的 PidState 上下文
        PidControlLoop.PidState restoredState = new PidControlLoop.PidState(30.0);
        restoredState.setLastError(10.0);
        restoredState.setLastSampleTimestamp(10_000L);
        restoredState.setFilteredVelocity(2.0);
        restoredState.getBaseState().setLastRecordedPV(70.0);
        restoredState.getBaseState().setLastAdjustTimestamp(10_000L);

        // 3) 全参构造函数：可调 ki, kd, derivativeFilterAlpha(0.5), state
        double ki = 0.4;
        double kd = 3.0;
        double alpha = 0.5;
        PidControlLoop loop = new PidControlLoop(fullConfig, ki, kd, alpha, restoredState);

        // t = 12_000ms (dt = 2.0s >= cooldown 1_000ms), PV = 72.0:
        // error = 80 - 72 = 8.0
        // rawVelocity = (72 - 70) / 2.0 = 1.0 -> filteredVelocity = 0.5 * 1.0 + 0.5 * 2.0 = 1.5
        // deltaP = 1.2 * (8.0 - 10.0) = -2.4
        // deltaI = 0.4 * 8.0 * 2.0 = +6.4
        // deltaD = (-1) * 3.0 * (1.5 - 2.0) = +1.5
        // delta = -2.4 + 6.4 + 1.5 = +5.5 -> nextOutput = 30.0 + 5.5 = 35.5
        StepResult result = loop.compute(72.0, 12_000L);

        assertTrue(result.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, result.getReason());
        assertEquals(5.5, result.getDelta(), EPSILON);
        assertEquals(35.5, result.getNewOutput(), EPSILON);
        assertEquals(alpha, loop.getDerivativeFilterAlpha(), EPSILON);
    }

    // =========================================================================
    // 三、控制核心特性（Order 9 ~ 13）
    // =========================================================================

    @Test
    @Order(9)
    @DisplayName("09. [核心特性-控制方向] 正作用（DIRECT，制冷/泄压）闭环方向与微分趋势验证")
    void test06_directActionDirection() {
        // 制冷场景：目标 25℃，PV 高于 SP 时增加制冷输出；PV 快速下降时微分提前刹车减小增幅
        StepConfig config = buildConfig(25.0, 0.5, 2.0, 50.0, 0.0, 100.0, 0L, ActionDirection.DIRECT, null);
        PidControlLoop loop = new PidControlLoop(config, 0.5, 1.0, 1.0, new PidControlLoop.PidState(10.0));

        // Step 1 (PV=30): error = 30 - 25 = +5.0 -> delta = 2.0 * 5 = +10 -> output = 20.0
        StepResult r1 = loop.compute(30.0, 10_000L);
        assertTrue(r1.isNeedAction());
        assertEquals(20.0, r1.getNewOutput(), EPSILON);

        // Step 2 (t=11_000ms, PV=28): error = +3.0, rawV = -2.0 (alpha=1.0 -> filteredV = -2.0)
        // deltaP = 2.0 * (3 - 5) = -4.0
        // deltaI = 0.5 * 3 * 1.0 = +1.5
        // deltaD = (+1.0) * 1.0 * (-2.0 - 0.0) = -2.0
        // delta = -4.5 -> output = 15.5
        StepResult r2 = loop.compute(28.0, 11_000L);
        assertTrue(r2.isNeedAction());
        assertEquals(15.5, r2.getNewOutput(), EPSILON);
    }

    @Test
    @Order(10)
    @DisplayName("10. [核心特性-死区过滤] 死区容差保持（WITHIN_DEAD_BAND）与速率连续跟踪验证")
    void test07_deadBandFilteringAndContinuousVelocityTracking() {
        StepConfig config = buildConfig(100.0, 2.0, 1.0, 50.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop loop = new PidControlLoop(config, 0.0, 2.0, 1.0, new PidControlLoop.PidState(50.0));

        // Step 1: PV=90 -> output = 60.0
        loop.compute(90.0, 1_000L);

        // Step 2: PV=99 (|error|=1.0 <= deadBand 2.0) -> 死区跳过，但内部速率更新为 (99-90)/1 = 9.0
        StepResult r2 = loop.compute(99.0, 2_000L);
        assertFalse(r2.isNeedAction());
        assertTrue(r2.isSkipped());
        assertTrue(r2.isWithinDeadBand());
        assertEquals(StepReason.WITHIN_DEAD_BAND, r2.getReason());
        assertEquals(60.0, r2.getNewOutput(), EPSILON);
        assertEquals(0.0, r2.getDelta(), EPSILON);
        assertEquals(9.0, loop.getInternalState().getFilteredVelocity(), EPSILON);

        // Step 3: PV=95 (离开死区, error=5.0), rawV = (95-99)/1 = -4.0
        // dP = 1.0*(5-1) = 4.0, dD = -1.0 * 2.0 * (-4.0 - 9.0) = +26.0 -> output = 60 + 30 = 90.0
        StepResult r3 = loop.compute(95.0, 3_000L);
        assertTrue(r3.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r3.getReason());
        assertEquals(90.0, r3.getNewOutput(), EPSILON);
    }

    @Test
    @Order(11)
    @DisplayName("11. [核心特性-冷却节流] 最小调节间隔冷却保护（COOLDOWN_ACTIVE）验证")
    void test08_cooldownProtection() {
        StepConfig config = buildConfig(100.0, 1.0, 1.0, 20.0, 0.0, 100.0, 5_000L, ActionDirection.REVERSE, null);
        PidControlLoop loop = new PidControlLoop(config, 0.1, 0.0, 0.0);

        // t=10_000ms 成功执行调节
        StepResult r1 = loop.compute(80.0, 10_000L);
        assertTrue(r1.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r1.getReason());
        assertEquals(20.0, r1.getNewOutput(), EPSILON);

        // t=12_000ms（间隔 2s < 5s 冷却期）触发节流跳过
        StepResult r2 = loop.compute(80.0, 12_000L);
        assertFalse(r2.isNeedAction());
        assertTrue(r2.isSkipped());
        assertEquals(StepReason.COOLDOWN_ACTIVE, r2.getReason());
        assertEquals(20.0, r2.getNewOutput(), EPSILON);
        assertEquals(0.0, r2.getDelta(), EPSILON);

        // t=15_000ms（间隔恰好 5s）恢复执行
        StepResult r3 = loop.compute(80.0, 15_000L);
        assertTrue(r3.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r3.getReason());
        assertTrue(r3.getNewOutput() > 20.0);
    }

    @Test
    @Order(12)
    @DisplayName("12. [核心特性-限幅抗饱和] 单步变化率限幅（maxStep）、饱和拦截（OUTPUT_SATURATED）与抗积分饱和")
    void test09_slewRateLimitSaturationAndAntiWindup() {
        StepConfig config = buildConfig(100.0, 0.5, 2.0, 15.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop loop = new PidControlLoop(config, 1.0, 0.0, 90.0);

        // Step 1: 理论 delta = 40，受 maxStep=15 限幅后为 +15，再受 outputMax=100 钳位 -> actualDelta=10
        StepResult r1 = loop.compute(80.0, 1_000L);
        assertTrue(r1.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r1.getReason());
        assertEquals(100.0, r1.getNewOutput(), EPSILON);
        assertEquals(10.0, r1.getDelta(), EPSILON);

        // Step 2: 持续正误差但已满负荷 100.0 -> 静默跳过 OUTPUT_SATURATED，不累积位置式积分残差
        StepResult r2 = loop.compute(80.0, 2_000L);
        assertFalse(r2.isNeedAction());
        assertTrue(r2.isSkipped());
        assertTrue(r2.isSaturated());
        assertEquals(StepReason.OUTPUT_SATURATED, r2.getReason());
        assertEquals(100.0, r2.getNewOutput(), EPSILON);
        assertEquals(0.0, r2.getDelta(), EPSILON);

        // Step 3: PV 超调到 105 (error = -5.0)，立即回调，无退出饱和区滞后
        StepResult r3 = loop.compute(105.0, 3_000L);
        assertTrue(r3.isNeedAction());
        assertEquals(StepReason.ADJUSTED_OK, r3.getReason());
        assertEquals(85.0, r3.getNewOutput(), EPSILON); // delta = -55 受 -maxStep=-15 限幅
    }

    @Test
    @Order(13)
    @DisplayName("13. [核心特性-微分与采样] 微分先行（修改设定值无冲击）与采样间隔 dt（0.05s~60s）钳位保护")
    void test10_derivativeOnMeasurementAndDtClamping() {
        // Part A: 微分先行测试 - PV 保持不变但大幅上调 SP，D 项不应产生冲击
        StepConfig spBefore = buildConfig(100.0, 0.5, 1.0, 100.0, 0.0, 200.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop.PidState state = new PidControlLoop.PidState(0.0);
        PidControlLoop.compute(state, spBefore, 0.0, 10.0, 1.0, 90.0, 1_000L); // output = 10.0

        StepConfig spAfter = buildConfig(120.0, 0.5, 1.0, 100.0, 0.0, 200.0, 0L, ActionDirection.REVERSE, null);
        StepResult afterSpJump = PidControlLoop.compute(state, spAfter, 0.0, 10.0, 1.0, 90.0, 2_000L);
        // PV 未变化，deltaD = 0，仅 deltaP = 1.0 * (30 - 10) = 20.0 -> output = 30.0
        assertTrue(afterSpJump.isNeedAction());
        assertEquals(30.0, afterSpJump.getNewOutput(), EPSILON);

        // Part B: dt 钳位测试（<50ms 钳位到 0.05s；>60s 钳位到 60.0s）
        StepConfig dtConfig = buildConfig(100.0, 0.5, 1.0, 1000.0, 0.0, 1000.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop dtLoop = new PidControlLoop(dtConfig, 1.0, 0.0, 0.0);
        dtLoop.compute(90.0, 1_000L); // output = 10.0

        // 10ms 极短间隔 -> dt 钳位为 0.05s -> deltaI = 1.0 * 10.0 * 0.05 = 0.5 -> 10.5
        StepResult fastSample = dtLoop.compute(90.0, 1_010L);
        assertEquals(10.5, fastSample.getNewOutput(), EPSILON);

        // 300s 断线重连超长间隔 -> dt 钳位为 60.0s -> deltaI = 1.0 * 10.0 * 60.0 = 600.0 -> 610.5
        StepResult slowSample = dtLoop.compute(90.0, 301_010L);
        assertEquals(610.5, slowSample.getNewOutput(), EPSILON);
    }

    // =========================================================================
    // 四、工程健壮性保障（Order 14 ~ 15）
    // =========================================================================

    @Test
    @Order(14)
    @DisplayName("14. [工程健壮性-状态管理] 手自动无扰切换（syncFeedback）与内部缓存驱逐（evictState）验证")
    void test11_bumplessTransferAndEvictState() {
        StepConfig config = buildConfig(100.0, 1.0, 1.0, 50.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop loop = new PidControlLoop(config, 0.2, 1.0, 10.0);

        loop.compute(80.0, 1_000L);
        loop.compute(85.0, 2_000L);
        assertNotEquals(0.0, loop.getInternalState().getFilteredVelocity());

        // 人工接管调整阀门开度至 65.0 后回填同步，并清零滤波速率防止伪微分冲击
        loop.syncFeedback(65.0);
        assertEquals(65.0, loop.getCurrentOutput(), EPSILON);
        assertEquals(0.0, loop.getInternalState().getFilteredVelocity(), EPSILON);

        // 静态缓存清理测试
        String deviceId = registerDevice("pid-evict-11");
        PidControlLoop.compute(deviceId, 80.0, config, 0.1, 0.1);
        assertNotNull(PidControlLoop.getInternalStateForMonitor(deviceId));
        PidControlLoop.evictState(deviceId);
        assertNull(PidControlLoop.getInternalStateForMonitor(deviceId));
    }

    @Test
    @Order(15)
    @DisplayName("15. [工程健壮性-参数校验] 非法构造参数与空指针安全防御验证")
    void test12_invalidArgumentsValidation() {
        StepConfig config = buildConfig(100.0, 1.0, 1.0, 50.0, 0.0, 100.0, 0L, ActionDirection.REVERSE, null);
        PidControlLoop.PidState state = new PidControlLoop.PidState(0.0);

        assertThrows(NullPointerException.class, () -> new PidControlLoop(null, 0.1, 0.1, 0.0));
        assertThrows(NullPointerException.class, () -> new PidControlLoop(config, 0.1, 0.1, null));
        assertThrows(NullPointerException.class, () -> PidControlLoop.compute(null, 50.0, config, 0.1, 0.1));

        assertThrows(IllegalArgumentException.class, () -> new PidControlLoop(config, -0.1, 0.1, 0.0));
        assertThrows(IllegalArgumentException.class, () -> new PidControlLoop(config, 0.1, -0.1, 0.0));
        assertThrows(IllegalArgumentException.class, () -> new PidControlLoop(config, 0.1, 0.1, 0.0, state));
        assertThrows(IllegalArgumentException.class, () -> new PidControlLoop(config, 0.1, 0.1, 1.1, state));
    }
}