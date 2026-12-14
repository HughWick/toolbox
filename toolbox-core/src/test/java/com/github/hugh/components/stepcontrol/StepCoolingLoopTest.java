package com.github.hugh.components.stepcontrol;

import com.github.hugh.components.stepcontrol.domain.StepConfig;
import com.github.hugh.components.stepcontrol.domain.StepResult;
import com.github.hugh.components.stepcontrol.domain.StepState;
import com.github.hugh.components.stepcontrol.enums.ActionDirection;
import com.github.hugh.components.stepcontrol.enums.StepReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class StepCoolingLoopTest {

    @Test
    @DisplayName("核心验证: 机房夏季散热（空调/散热风机）降温闭环控制验证 (正作用 DIRECT 模式)")
    void testCoolingContinuousRegulation_DirectAction() {
        // =========================================================================
        // 1. 物理环境与受控对象模型构建 (机房制冷温控):
        // 假设满载服务器自然发热底温 = 36.0 ℃ (无制冷介入时的物理平衡温度)
        // 空调/散热风机满开(100%输出)时的最大降温能力 = 20.0 ℃ (即满负荷时可降至 16.0 ℃)
        // 目标设定值 SP = 24.0 ℃
        // =========================================================================
        final double ambientBaseTemp = 36.0;         // 无制冷时的环境基准温度 (℃)
        final double maxCoolingCapacity = 20.0;     // 制冷系统满载最大降温能力 (℃)
        final double targetSP = 24.0;               // 目标恒温设定值 (℃)

        // 物理可行性先验检查:
        // ① 自然底温不能低于设定值 (因为制冷系统无法提供正向升温)
        assertTrue(ambientBaseTemp >= targetSP,
                "自然底温低于目标设定值，纯制冷执行器无法制热，系统物理不可达！");
        // ② 极限降温深度必须能够覆盖目标 SP
        assertTrue((ambientBaseTemp - maxCoolingCapacity) <= targetSP,
                "制冷系统最大降温能力不足，即使100%输出也无法达到目标温度！");

        // =========================================================================
        // 2. 控制器参数配置 (正作用控制: 温度越高，开度需越大):
        // 目标 SP = 24.0 ℃
        // 死区 DeadBand = 0.5 ℃ (允许在 23.5 ~ 24.5 ℃ 之间稳定，避免执行器频繁动作)
        // 增益系数 Kp = 4.5 (%/℃) (每偏离 1.0℃ 期望步进调节 4.5% 功率)
        // 单次最大步长限制 MaxStep = 25.0% (防机械冲击与过冲)
        // =========================================================================
        StepConfig config = new StepConfig(
                targetSP,
                0.5,                    // 死区容差 ±0.5 ℃
                4.5,                    // 比例增益 Kp
                25.0,                   // 单次最大动作步长限制 25%
                0.0,                    // 最小输出 0% (关闭制冷)
                100.0,                  // 最大输出 100% (全速制冷)
                1000L,                  // 最小动作间隔 (1秒)
                0.0,
                ActionDirection.DIRECT  // 【正作用】：温度越高于SP，制冷输出越需要增大
        );

        // 初始开度 0% (初始机房温度 = 36.0 ℃，处于高温报警区)
        StepControlLoop loop = new StepControlLoop(config, 0.0);

        System.out.println("\n=========================================================================================================");
        System.out.printf("               [IoT 闭环控制] 高温机房散热至目标温度 %.1f ℃ 仿真演化日志 (初始底温: %.1f ℃)\n", targetSP, ambientBaseTemp);
        System.out.println("=========================================================================================================");
        System.out.printf("%-4s | %-9s | %-10s | %-8s | %-11s | %-12s | %-10s | %-18s\n",
                "轮次", "仿真时间", "当前温度(PV)", "目标(SP)", "控制误差(e)", "制冷开度(CV)", "步进(Δ)", "决策动作 / 状态");
        System.out.println("---------------------------------------------------------------------------------------------------------");

        long simulatedTime = 10000L;
        int stableCount = 0;
        int maxRounds = 10;

        for (int round = 1; round <= maxRounds; round++) {
            // 物理环境模型计算当前实际机房温度:
            // 制冷输出越大，机房实际温度越低: PV = BaseTemp - (CV / 100.0) * MaxCoolingCapacity
            double currentTemp = ambientBaseTemp - (loop.getCurrentOutput() / 100.0) * maxCoolingCapacity;
            // 闭环控制器计算决策
            StepResult result = loop.compute(currentTemp, simulatedTime);
            String timeStr = String.format("+%02ds", (round - 1) * 2);
            String actionDesc = formatActionDescription(result);
            // 正作用控制中，偏差通常定义为: e = PV - SP (正偏差驱动正调节)
            double error = currentTemp - config.getSetPoint();
            System.out.printf("#%-5d | %-10s | %8.2f ℃   | %8.1f | %+10.2f | %10.2f %% | %+9.2f %% | %s\n",
                    round, timeStr, currentTemp, config.getSetPoint(),
                    error,
                    loop.getCurrentOutput(),
                    result.getDelta(),
                    actionDesc
            );

            // 稳态命中判定: 命中死区 或 触发输出饱和防积分/过冲状态
            if (result.getReason() == StepReason.WITHIN_DEAD_BAND
                    || result.getReason() == StepReason.OUTPUT_SATURATED) {
                stableCount++;
            }

            simulatedTime += 2000L; // 模拟每 2 秒一个调节周期
        }
        System.out.println("=========================================================================================================\n");

        // =========================================================================
        // 3. 算法收敛性与稳态断言:
        // =========================================================================
        double finalTemp = ambientBaseTemp - (loop.getCurrentOutput() / 100.0) * maxCoolingCapacity;

        // 断言一: 系统具备良好阻尼与稳定性，在 10 轮中有 5 轮以上维持在稳态死区内
        assertTrue(stableCount >= 5,
                String.format("系统未能保持稳态，稳态周期数不足: %d/5", stableCount));

        // 断言二: 最终控制结果必须落在死区允许范围内 (|PV - SP| <= DeadBand)
        assertTrue(Math.abs(finalTemp - targetSP) <= config.getDeadBand(),
                String.format("最终温度未落在死区范围内！最终温度: %.2f ℃, 目标: %.1f ℃, 死区: ±%.1f ℃",
                        finalTemp, targetSP, config.getDeadBand()));
    }


    @Test
    @DisplayName("空调外挂闭环调温: 通用工况自适应仿真与稳态验证")
    void testAirConditionerSetTempRegulation() {
        // =========================================================================
        // 1. 【业务配置区】（未来在此处随意替换任何数值，算法与仿真均自适应）
        // =========================================================================
        final double targetSP = 24.0;             // 目标期望室温 (℃)
        final double ambientBaseTemp = 45.0;      // 外部环境底温 (℃) -> 可任意换为 35.0, 45.0, 50.0 等
        final double deadBand = 0.5;              // 稳态死区 (±℃)
        final double kp = 0.8;                    // 比例增益 (无量纲)
        final double maxStep = 2.0;               // 单次最大安全调温步长 (℃)
        final double minAcSetTemp = 16.0;         // 空调物理支持的最低设定值 (℃)
        final double maxAcSetTemp = 30.0;         // 空调物理支持的最高设定值 (℃)
        final double initialAcSetTemp = 26.0;     // 初始下发空调设定值 (℃)

        // 空调额定最大降温温降 (℃): 真实机房选型必须大于 (环境底温 - 目标温度)
        // 此处设置具备 5℃ 工程冗余的制冷能力，确保物理上可达
        final double maxCoolingCapacity = Math.max(30.0, (ambientBaseTemp - targetSP) + 5.0);

        // =========================================================================
        // 2. 闭环控制器初始化 (REVERSE 反作用回路: 室温越热，下发的设定值越低)
        // =========================================================================
        StepConfig config = new StepConfig(
                targetSP,
                deadBand,
                kp,
                maxStep,
                minAcSetTemp,
                maxAcSetTemp,
                1000L,
                0.0,
                ActionDirection.REVERSE
        );
        StepControlLoop loop = new StepControlLoop(config, initialAcSetTemp);

        // =========================================================================
        // 3. 动态计算仿真周期 (确保无论温差多大，都有足够步数走完逼近段并观察稳态)
        // =========================================================================
        final int requiredStableRounds = 5; // 断言要求至少维持稳态的周期数
        // 估算逼近所需最大步数 = 初始最大可能温差 / 单步步长，外加富余缓冲
        int approachRounds = (int) Math.ceil(Math.abs(ambientBaseTemp - targetSP) / maxStep) + 3;
        int maxRounds = approachRounds + requiredStableRounds;

        System.out.println("\n=========================================================================================================");
        System.out.printf("   [IoT 闭环控制] 机房调温仿真 | 目标: %.1f ℃ | 底温: %.1f ℃ | 最大制冷能力: %.1f ℃\n",
                targetSP, ambientBaseTemp, maxCoolingCapacity);
        System.out.println("=========================================================================================================");
        System.out.printf("%-4s | %-7s | %-12s | %-8s | %-11s | %-12s | %-10s | %-18s\n",
                "轮次", "仿真时间", "当前温度(PV)", "目标(SP)", "控制误差(e)", "空调设定(CV)", "步进(Δ)", "决策动作 / 状态");
        System.out.println("---------------------------------------------------------------------------------------------------------");

        long simulatedTime = 10000L;
        int stableCount = 0;
        double currentTemp = 0.0;

        // =========================================================================
        // 4. 闭环步进驱动与物理演化循环
        // =========================================================================
        for (int round = 1; round <= maxRounds; round++) {
            // [物理环境模型] 空调设定越低，制冷出力占比越大 (16℃ 对应 100% 出力，30℃ 对应 0% 出力)
            double coolingRatio = (maxAcSetTemp - loop.getCurrentOutput()) / (maxAcSetTemp - minAcSetTemp);
            currentTemp = ambientBaseTemp - coolingRatio * maxCoolingCapacity;

            // [控制器计算决策]
            StepResult result = loop.compute(currentTemp, simulatedTime);

            // 打印控制日志
            String timeStr = String.format("+%02ds", (round - 1) * 2);
            String actionDesc = formatActionDescription(result);
            double error = currentTemp - config.getSetPoint();

            System.out.printf("#%-5d | %-7s | %8.2f ℃   | %6.1f ℃ | %+10.2f | %8.2f ℃   | %+8.2f ℃  | %s\n",
                    round, timeStr, currentTemp, config.getSetPoint(),
                    error,
                    loop.getCurrentOutput(),
                    result.getDelta(),
                    actionDesc
            );

            // 稳态命中判定: 温度落入死区
            if (result.getReason() == StepReason.WITHIN_DEAD_BAND) {
                stableCount++;
            }

            simulatedTime += 2000L; // 模拟周期推进 2 秒
        }
        System.out.println("=========================================================================================================\n");

        // =========================================================================
        // 5. 工程断言 (自适应验证收敛性与控制品质)
        // =========================================================================
        // 断言一: 系统具备良好阻尼与稳定性，必须在死区内持续保持足够的周期数
        assertTrue(stableCount >= requiredStableRounds,
                String.format("系统未能保持稳态，稳态周期不足: %d/%d (当前底温 %.1f ℃，目标 %.1f ℃)",
                        stableCount, requiredStableRounds, ambientBaseTemp, targetSP));

        // 断言二: 最终温度必须精确锁定在死区范围之内 (|PV - SP| <= deadBand)
        assertTrue(Math.abs(currentTemp - targetSP) <= config.getDeadBand(),
                String.format("最终温度未落在死区范围内！当前室温: %.2f ℃, 目标: %.1f ℃, 死区: ±%.1f ℃",
                        currentTemp, targetSP, config.getDeadBand()));
    }

    /**
     * 辅助格式化决策动作描述 (适配控制循环返回的原因枚举)
     */
    private String formatActionDescription(StepResult result) {
        if (result == null) {
            return "[空响应]";
        }
        if (result.getReason() == StepReason.WITHIN_DEAD_BAND) {
            return "[维持] 当前温度已进入死区目标区间，保持当前设定";
        }
        if (result.getReason() == StepReason.OUTPUT_SATURATED) {
            return "[维持] 输出已达物理极限抗饱和状态，拦截无效指令";
        }
        return String.format("[调节] Δ=%+.2f℃ -> 下发设备更新设定值", result.getDelta());
    }
    @Test
    @DisplayName("空调外挂闭环调温: 模拟跌破20℃突发过冷冲击与动态噪声反复平衡")
    void testDynamicDisturbanceAndRecoveryLoop() {
        // =========================================================================
        // 1. 【工况与算法参数配置区】(可根据业务随时替换)
        // =========================================================================
        final double targetSP = 24.0;             // 目标设定点: 期望室温 24.0 ℃
        final double ambientBaseTemp = 45.0;      // 基础环境底温: 45.0 ℃
        final double deadBand = 0.5;              // 死区范围: ±0.5 ℃ (23.5 ~ 24.5 ℃)
        final double kp = 0.8;                    // 比例增益
        final double maxStep = 2.0;               // 单次最大步长: 2.0 ℃
        final double minAcSetTemp = 16.0;         // 空调最低设定: 16.0 ℃
        final double maxAcSetTemp = 30.0;         // 空调最高设定: 30.0 ℃
        final double initialAcSetTemp = 26.0;     // 初始空调设定: 26.0 ℃
        final double maxCoolingCapacity = 30.0;   // 空调最大降温能力: 30.0 ℃

        StepConfig config = new StepConfig(
                targetSP,
                deadBand,
                kp,
                maxStep,
                minAcSetTemp,
                maxAcSetTemp,
                1000L,
                0.0,
                ActionDirection.REVERSE // 反作用：太热降温(CV↓)，太冷升温(CV↑)
        );
        StepControlLoop loop = new StepControlLoop(config, initialAcSetTemp);

        System.out.println("\n=========================================================================================================");
        System.out.printf("   [IoT 闭环控制] 机房动态抗扰仿真 | 目标: %.1f ℃ | 底温: %.1f ℃ | 最大制冷能力: %.1f ℃\n",
                targetSP, ambientBaseTemp, maxCoolingCapacity);
        System.out.println("=========================================================================================================");
        System.out.printf("%-4s | %-7s | %-12s | %-8s | %-11s | %-12s | %-10s | %-18s\n",
                "轮次", "仿真时间", "当前温度(PV)", "目标(SP)", "控制误差(e)", "空调设定(CV)", "步进(Δ)", "决策动作 / 状态");
        System.out.println("---------------------------------------------------------------------------------------------------------");

        // 固定种子，确保单测执行结果可重复、不偶发失败
        Random random = new Random(42);
        long simulatedTime = 10000L;
        int maxRounds = 14;

        double minRecordedTemp = Double.MAX_VALUE;
        boolean detectedHeatingAction = false;
        int inDeadBandCount = 0;
        double currentTemp = 0.0;

        for (int round = 1; round <= maxRounds; round++) {
            // 1. 空调基础热响应模型
            double coolingRatio = (maxAcSetTemp - loop.getCurrentOutput()) / (maxAcSetTemp - minAcSetTemp);
            double baseRoomTemp = ambientBaseTemp - coolingRatio * maxCoolingCapacity;

            // 2. 模拟环境动态扰动:
            // - 在第 5 轮注入突发强冷风扰动 (-5.2 ℃)，模拟外部冲击使室温跌破 20 ℃
            // - 第 6 轮扰动衰减为 -2.5 ℃，第 7 轮衰减为 -0.8 ℃，后续恢复
            double shockDisturbance = 0.0;
            if (round == 5) {
                shockDisturbance = -5.2; // 跌破 20 ℃
            } else if (round == 6) {
                shockDisturbance = -2.5;
            } else if (round == 7) {
                shockDisturbance = -0.8;
            }

            // 3. 模拟传感器与微气流的高斯随机浮动 (±0.3 ℃)
            double randomNoise = (random.nextDouble() - 0.5) * 0.6;

            // 合成当前实际传感器检测温度 (PV)
            currentTemp = baseRoomTemp + shockDisturbance + randomNoise;
            minRecordedTemp = Math.min(minRecordedTemp, currentTemp);

            // 控制器决策
            StepResult result = loop.compute(currentTemp, simulatedTime);
            String timeStr = String.format("+%02ds", (round - 1) * 2);
            String actionDesc = formatActionDescription(result);
            double error = currentTemp - config.getSetPoint();

            // 检测控制器是否触发过冷拉高 CV 的动作
            if (result.getDelta() > 0.0) {
                detectedHeatingAction = true;
            }

            if (result.getReason() == StepReason.WITHIN_DEAD_BAND) {
                inDeadBandCount++;
            }

            System.out.printf("#%-5d | %-7s | %8.2f ℃   | %6.1f ℃ | %+10.2f | %8.2f ℃   | %+8.2f ℃  | %s\n",
                    round, timeStr, currentTemp, config.getSetPoint(),
                    error,
                    loop.getCurrentOutput(),
                    result.getDelta(),
                    actionDesc
            );

            simulatedTime += 2000L;
        }
        System.out.println("=========================================================================================================\n");

        // =========================================================================
        // 4. 业务断言与抗扰动收敛性检验
        // =========================================================================
        // 断言一: 仿真期间确实成功模拟了跌破 20 ℃ 的突发过冷极端工况
        assertTrue(minRecordedTemp < 20.0,
                String.format("仿真未能触发跌破 20℃ 的工况，记录的最低温度为: %.2f ℃", minRecordedTemp));

        // 断言二: 控制器在遭遇过冷时，必须做出正向反拉动作（调高空调设定温度以降低制冷）
        assertTrue(detectedHeatingAction, "控制器在遭遇过冷扰动时未能做出正向调高升温动作！");

        // 断言三: 扰动退去后，系统能够迅速克服残留随机噪声，并在死区内保持稳定平衡
        assertTrue(Math.abs(currentTemp - targetSP) <= config.getDeadBand() + 0.3,
                String.format("系统未能恢复平衡！最终温度: %.2f ℃, 偏离目标过多", currentTemp));
        assertTrue(inDeadBandCount >= 4, "系统在死区内平衡的周期过少，说明抗扰性不足！");
    }


    @Test
    @DisplayName("开关量闭环控制: 加热器启停滞回控制 (仅输出 true/false)")
    void testHeaterOnOffSwitchControl_ReverseAction() {
        // =========================================================================
        // 1. 物理环境与加热器参数配置:
        // 目标温度 SP = 24.0 ℃，滞回死区 ±1.0 ℃ -> 控制区间 [23.0 ℃, 25.0 ℃]
        // - 低于 23.0 ℃: 输出 true  (开启加热器)
        // - 高于 25.0 ℃: 输出 false (关闭加热器)
        // - 区间内 [23.0, 25.0]: 保持当前开关状态 (防继电器频繁抖动)
        // =========================================================================
        final double targetSP = 24.0;
        final double deadBand = 1.0;        // 滞回半宽 (±1.0 ℃)
        final double kp = 10.0;             // 关键约束: kp >= 1.0 / deadBand，确保越过死区后单步必达极限
        final double maxStep = 1.0;         // 单次最大步进 1.0，实现 0.0 <-> 1.0 瞬间切换
        final double outputMin = 0.0;       // 0.0 -> false (关闭加热)
        final double outputMax = 1.0;       // 1.0 -> true  (开启加热)
        final long cooldownMs = 1000L;      // 最小切换保护间隔 1 秒

        StepConfig config = new StepConfig(
                targetSP,
                deadBand,
                kp,
                maxStep,
                outputMin,
                outputMax,
                cooldownMs,
                0.0,
                ActionDirection.REVERSE     // 反作用: 温度越低越需要开启加热
        );

        // 初始状态: 加热器关闭 (0.0 -> false)，初始室温较冷 (20.0 ℃)
        StepControlLoop loop = new StepControlLoop(config, 0.0);
        double currentTemp = 20.0;
        final double ambientTemp = 15.0;    // 外部寒冷环境底温 15.0 ℃

        System.out.println("\n=========================================================================================================");
        System.out.printf("   [IoT 开关温控] 加热器启停滞回仿真 | 目标: %.1f ℃ | 滞回区间: [%.1f ℃, %.1f ℃] | 环境底温: %.1f ℃\n",
                targetSP, targetSP - deadBand, targetSP + deadBand, ambientTemp);
        System.out.println("=========================================================================================================");
        System.out.printf("%-4s | %-7s | %-12s | %-8s | %-11s | %-12s | %-20s\n",
                "轮次", "仿真时间", "当前温度(PV)", "目标(SP)", "控制误差(e)", "加热器开关", "决策原因 / 状态");
        System.out.println("---------------------------------------------------------------------------------------------------------");

        long simulatedTime = 10000L;
        int maxRounds = 10;
        boolean everTurnedOn = false;
        boolean everTurnedOffAfterOn = false;
        int deadBandHoldCount = 0;

        for (int round = 1; round <= maxRounds; round++) {
            // 控制器计算
            StepResult result = loop.compute(currentTemp, simulatedTime);

            // 校验底层输出严格为 0.0 或 1.0，绝不会出现小数中间态
            double rawOutput = loop.getCurrentOutput();
            assertTrue(Double.compare(rawOutput, 0.0) == 0 || Double.compare(rawOutput, 1.0) == 0,
                    "开关控制模式下输出只能为 0.0 或 1.0，实际输出: " + rawOutput);

            // 映射为纯布尔开关量: true=开启加热, false=关闭加热
            boolean heaterOn = rawOutput >= 0.5;

            if (heaterOn) {
                everTurnedOn = true;
            } else if (everTurnedOn) {
                everTurnedOffAfterOn = true;
            }
            if (result.getReason() == StepReason.WITHIN_DEAD_BAND) {
                deadBandHoldCount++;
            }

            String timeStr = String.format("+%02ds", (round - 1) * 2);
            double error = config.getSetPoint() - currentTemp;
            String stateDesc = switch (result.getReason()) {
                case ADJUSTED_OK -> heaterOn ? "[动作] 低于下限 -> 开启加热(true)" : "[动作] 高于上限 -> 关闭加热(false)";
                case WITHIN_DEAD_BAND -> "[保持] 处于滞回区间，维持当前开关状态";
                case OUTPUT_SATURATED -> "[保持] 已处于目标开关状态(饱和维持)";
                case COOLDOWN_ACTIVE -> "[拦截] 处于最小启停保护冷却期";
            };

            System.out.printf("#%-5d | %-7s | %8.2f ℃   | %6.1f ℃ | %+10.2f | %-12s | %s\n",
                    round, timeStr, currentTemp, config.getSetPoint(),
                    error, heaterOn, stateDesc);

            // 模拟一阶热惯性物理环境演化 (供下一轮检测):
            // 加热开启时提供 +2.2 ℃/周期 制热功率；同时存在环境散热损失 0.10 * (当前室温 - 环境底温)
            double heatPower = heaterOn ? 2.2 : 0.0;
            double heatLoss = 0.10 * (currentTemp - ambientTemp);
            currentTemp = currentTemp + heatPower - heatLoss;

            simulatedTime += 2000L;
        }
        System.out.println("=========================================================================================================\n");

        // =========================================================================
        // 2. 开关行为断言验证:
        // =========================================================================
        assertTrue(everTurnedOn, "低温时加热器必须触发开启 (true)！");
        assertTrue(everTurnedOffAfterOn, "升温超过上限后加热器必须触发关闭 (false)！");
        assertTrue(deadBandHoldCount >= 3, "未体现滞回死区保持特性，开关可能过于频繁！");
    }

    @Test
    @DisplayName("【生产接入·开关温控】37.0℃ ± 0.2℃ 恒温加热器滞回控制 (3参免传基准，仅输出 true/false)")
    void testProductionApi_ThermostatSwitch37Degrees() {
        // 0. 准备设备标识并清理状态池（保证单测独立性）
        final String deviceId = "incubator_heater_37c";
        StepControlLoop.evictState(deviceId);

        // 1. 物理环境特征 (如恒温培养箱/保温箱)
        final double ambientBaseTemp = 25.0; // 环境室温 25.0 ℃
        final double targetSP = 37.0;        // 目标恒温 37.0 ℃
        final double deadBand = 0.2;         // 滞回容差 ±0.2 ℃ (稳定区间: 36.8 ℃ ~ 37.2 ℃)

        // 2. 开关量配置:
        // - outputMin = 0.0 (false: 关闭加热), outputMax = 1.0 (true: 开启加热)
        // - maxStep = 1.0: 允许单次直接在 0.0 <-> 1.0 间切换
        // - gain = 10.0 (>= 1.0 / 0.2): 保证只要越过 ±0.2℃ 死区，步进必定满幅切换，不产生小数开度
        // - cooldownMs = 0L: 单测连续循环置 0，最后再验证真实时钟冷却节流
        StepConfig config = new StepConfig(
                targetSP,
                deadBand,
                10.0,
                1.0,
                0.0,
                1.0,
                0L,
                0.0,
                ActionDirection.REVERSE // 反作用: 低于 36.8℃ 开启(true)，高于 37.2℃ 关闭(false)
        );

        System.out.println("\n=========================================================================================================");
        System.out.printf("   [生产方法开关温控] 设备ID: %s | 目标: %.1f ℃ | 滞回区间: [%.1f ℃, %.1f ℃]\n",
                deviceId, config.getSetPoint(), targetSP - deadBand, targetSP + deadBand);
        System.out.println("=========================================================================================================");
        System.out.printf("%-4s | %-10s | %-8s | %-12s | %-10s | %-28s\n",
                "轮次", "当前温度(PV)", "目标(SP)", "开关输出", "步进(Δ)", "决策动作 / 状态");
        System.out.println("---------------------------------------------------------------------------------------------------------");

        // 初始状态: 箱内温度 35.8 ℃（低于下限 36.8 ℃），加热器物理开关初始为关闭 (false)
        double currentTemp = 35.80;
        boolean simulatedHeaterOn = false;

        boolean everTurnedOn = false;
        boolean everTurnedOffAfterOn = false;
        int deadBandHoldCount = 0;
        int maxRounds = 10;

        for (int round = 1; round <= maxRounds; round++) {
            // 从第 2 轮开始，先根据上一轮的执行器开关状态推进物理温度变化
            if (round > 1) {
                double heatPower = simulatedHeaterOn ? 0.55 : 0.0;
                double heatLoss = 0.02 * (currentTemp - ambientBaseTemp);
                currentTemp = currentTemp + heatPower - heatLoss;
            }

            // =====================================================================
            // 生产环境唯一调用的三参数方法（使用系统真实时间，状态由底层自动托管）
            // =====================================================================
            StepResult result = StepControlLoop.compute(deviceId, currentTemp, config);

            // 校验底层状态上下文已自动初始化，且输出严格只能是 0.0 或 1.0
            StepState monitorState = StepControlLoop.getInternalStateForMonitor(deviceId);
            assertNotNull(monitorState, "首次调用后，底层必须已自动初始化该设备的状态上下文");
            double rawOutput = monitorState.getCurrentOutput();
            assertTrue(Double.compare(rawOutput, 0.0) == 0 || Double.compare(rawOutput, 1.0) == 0,
                    "开关模式下输出只能为 0.0 或 1.0，实际输出: " + rawOutput);

            // 业务执行动作: 仅当底层判定需要切换动作时，更新硬件继电器开关 (true/false)
            if (result.isNeedAction()) {
                simulatedHeaterOn = result.getNewOutput() >= 0.5;
            }

            if (simulatedHeaterOn) {
                everTurnedOn = true;
            } else if (everTurnedOn) {
                everTurnedOffAfterOn = true;
            }
            if (result.getReason() == StepReason.WITHIN_DEAD_BAND) {
                deadBandHoldCount++;
            }

            String actionDesc;
            if (result.getReason() == StepReason.ADJUSTED_OK) {
                actionDesc = simulatedHeaterOn
                        ? "[下发动作] 低于 36.8℃ -> 输出 true (开启加热)"
                        : "[下发动作] 高于 37.2℃ -> 输出 false (关闭加热)";
            } else if (result.getReason() == StepReason.WITHIN_DEAD_BAND) {
                actionDesc = "[滞回保持] 位于 [36.8, 37.2] 区间，维持当前开关";
            } else if (result.getReason() == StepReason.OUTPUT_SATURATED) {
                actionDesc = "[状态维持] 已处于目标极限开关状态，无需重复下发";
            } else {
                actionDesc = "[拦截/其他] " + result.getReason();
            }

            System.out.printf("#%-5d | %8.2f ℃ | %6.1f ℃ | %-12s | %+8.1f   | %s\n",
                    round, currentTemp, config.getSetPoint(),
                    simulatedHeaterOn, result.getDelta(), actionDesc);
        }
        System.out.println("=========================================================================================================\n");

        // 1. 开关逻辑与滞回稳定性断言
        assertTrue(everTurnedOn, "低温启动时必须输出 true 开启加热！");
        assertTrue(everTurnedOffAfterOn, "温度超过 37.2℃ 上限后必须输出 false 关闭加热！");
        assertTrue(deadBandHoldCount >= 3, "未在 [36.8, 37.2] 滞回区间内保持状态，可能导致继电器频繁抖动！");
        assertTrue(Math.abs(currentTemp - targetSP) <= deadBand,
                String.format("最终温度 %.2f ℃ 未控制在 %.1f ± %.1f ℃ 范围内！", currentTemp, targetSP, deadBand));

        // 2. 验证真实系统时钟下的冷却防抖（Cooldown）保护（防止继电器短时间频繁通断）
        config.setCooldownMs(5000L);
        StepResult throttledResult = StepControlLoop.compute(deviceId, 35.0, config);
        assertEquals(StepReason.COOLDOWN_ACTIVE, throttledResult.getReason(),
                "开启 Cooldown 后，短时间内的重复开关指令必须被节流拦截！");
    }
}
