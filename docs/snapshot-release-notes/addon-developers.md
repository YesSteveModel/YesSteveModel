# 新版变更说明（附属模组与联动开发者篇）

本文面向计划基于 YSM 开发附属模组或做第三方联动的 Java 开发者，整理当前快照版已经开放的公共 API、全部注解用法以及 `EntityComponent` 生命周期。

> [!IMPORTANT]
> 快照期所有对外 ABI 均带有 `-unstable` 后缀（要求版本精确匹配），接口尚未最终冻结。跨快照升级时请使用对应版本的 YSM 制品重新编译你的附属模组。

## 本文索引

- [1. 构建配置与兼容校验方式](#1-构建配置与兼容校验方式)
- [2. 公共注解一览与用法](#2-公共注解一览与用法)
- [3. 当前已有公共 API（务必留意事件总线与时机）](#3-当前已有公共-api务必留意事件总线与时机)
- [4. EntityComponent](#4-entitycomponent)
- [5. 近期计划能力](#5-近期计划能力)

## 1. 构建配置与兼容校验方式

为了让你在玩家**没装 YSM** 或 **YSM 版本不兼容** 时也不会直接崩溃，YSM 提供了一套运行时检查机制：注解处理器会在编译时追踪你的扩展代码对 YSM 类型的引用，生成 `<Class>CompatibilityChecker`；运行期在真正加载你的扩展类**之前**先跑一遍 checker，不兼容就安静跳过，不会触发 `NoClassDefFoundError`。

### Gradle 依赖配置

编译依赖和 `annotationProcessor` 必须指向**同一份无 classifier 的 YSM JAR**。处理器内部已经自带重定位后的 ASM，**不要**再单独往 `annotationProcessor` 里加 ASM 依赖：

```groovy
// ForgeGradle
dependencies {
    compileOnly fg.deobf("com.elfmcys:ysm:${ysm_version}")
    annotationProcessor "com.elfmcys:ysm:${ysm_version}" // 不要对 annotationProcessor 套 fg.deobf
}

// NeoForge ModDev / LegacyForge
dependencies {
    modCompileOnly "com.elfmcys:ysm:${ysm_version}"
    annotationProcessor "com.elfmcys:ysm:${ysm_version}"
}
```

如果你的扩展代码把辅助类拆到了别的包里，可以通过编译器参数 `-Aysm.compat.ownedPackages=com.example.addon.ysm`（或直接填在注解的 `value` 参数里）告诉处理器一起跟踪。

`mods.toml` 中建议声明可选依赖与加载顺序：

```toml
[[dependencies.your_addon]]
modId = "ysm"
mandatory = false
ordering = "AFTER"
versionRange = "[3.0,)"
side = "BOTH"
```

> [!WARNING]
> **新手最容易踩的第一个坑**：负责调用 `XxxCompatibilityChecker.check()` 的引导类，其继承链、字段类型和方法签名里**绝对不能直接出现任何 YSM 类型**，否则在没有 YSM 的环境里，还没来得及执行 `check()` 就会先炸类加载异常。

## 2. 公共注解一览与用法

所有公开注解都在 `com.elfmcys.ysm.api.annotation` 包下。本节介绍兼容性校验与事件监听注解（配套枚举为同包顶层类型 `Side`）。

### `@YsmExtension`

手动接入兼容性检查时使用，可标在类或方法上（`@Retention(SOURCE)`，类级和方法级不能混用）：

- `String[] value() default {}`：需要一并纳入字节码调用图跟踪的自有包前缀。
- `Side side() default Side.COMMON`：`Side.COMMON` / `Side.CLIENT` / `Side.SERVER`。（注意：`Side` 是顶层枚举 `com.elfmcys.ysm.api.annotation.Side`，**不是** `YsmExtension.Side`。）
- **生成结果**：标在类上会生成 `<OwnerName>CompatibilityChecker.check()`；标在方法上会把同名重载合并成一组（要求 `side` 一致），生成 `check<CapitalizedMethodName>()`。返回 `Result`，通过 `result.isCompatible()` 和 `result.coverageComplete()` 判断结果。

### `@YsmEventHandler`

如果你只是想监听 YSM 的运行时渲染事件，这是最省事的自动发现注解（`@Retention(RUNTIME)`，`@Target(TYPE)`）：

- 参数：`String[] value() default {}`，`Side side() default Side.COMMON`。
- 类要求：必须是 `public` 非抽象顶层类或 `public static` 内部类（所有外层类都须是 `public`），带 `public` 无参构造器，且**不能**和类级 `@YsmExtension` 一起标。
- YSM 会在 **`FMLLoadCompleteEvent`** 阶段扫描注解（不提前加载你的类），先跑一遍生成的 checker，通过后再实例化并注册到 **YSM 模组总线**；就算注册中途抛错也会自动回滚注销，不会波及其他处理器。

## 3. 当前已有公共 API（务必留意事件总线与时机）

### 事件一览

YSM 当前的公共事件分布在**两条不同的总线**上，且注册时机有明确区别，对接时一定要看清：

| 事件类 | 所在总线 | 可取消 | 用途与容易踩的坑 |
| --- | --- | --- | --- |
| `com.elfmcys.ysm.api.model.event.RegisterModelLocatorEvent` | **YSM 模组总线** | 否 | 按 `ModelKind`（`HUMANOID_FULL`、`HUMANOID_FIRST_PERSON`、`PROJECTILE`、`VEHICLE`）调用 `register(String locatorName)` 注册定位骨骼（每类上限 255 个）。**坑点**：它在客户端启动阶段触发，**早于 `FMLLoadCompleteEvent`**，所以用 `@YsmEventHandler` 根本收不到！请用 `@YsmExtension` 校验后，在更早阶段（如模组构造或 `FMLCommonSetupEvent`）主动调用 `YesSteveModel.registerEventHandler(handler)` 注册。 |
| `com.elfmcys.ysm.api.rendering.event.RenderModelEvent` | **YSM 模组总线** | 是 | 模型主绘制前触发，取消后可由你接管绘制。直接用 `@YsmEventHandler` 即可收到。 |
| `com.elfmcys.ysm.api.rendering.event.RenderLayerEvent` | **YSM 模组总线** | 是 | 渲染附着层前触发，取消后跳过 YSM 内置附着层。直接用 `@YsmEventHandler` 即可收到。 |
| `com.elfmcys.ysm.event.api.SpecialPlayerRenderEvent` | **`MinecraftForge.EVENT_BUS`** | 是 | 玩家第三人称与第一人称手臂渲染前触发，可取消渲染或通过 `setTextureLocationOverride(...)` 覆写纹理。**坑点**：它发在 Forge 总线上，**`@YsmEventHandler` 收不到**，请自行注册到 `MinecraftForge.EVENT_BUS`。 |

> [!CAUTION]
>
> - **渲染对象的借用红线**：`RenderModelEvent` 与 `RenderLayerEvent` 传进来的 `pose()`/`poseStack()`、`buffer()`、`renderData()` 仅在当次绘制内有效，千万不要缓存到下一帧、传给其他线程，或在回调里触发换模、重置或销毁。
> - **暂未接通的接口**：`com.elfmcys.ysm.api.rendering.type.RenderStateModifier` 虽然在代码里存在，但目前没有任何调用点；以前文档中提过的 `RegisterRenderStateModifierEvent` 在当前源码中**并不存在**，暂时不要依赖。

### 其他公共入口

- **主入口辅助（`com.elfmcys.ysm.YesSteveModel`）**：
  - `YesSteveModel.isAvailable()`：判断 native 运行时是否就绪。
  - `YesSteveModel.isMobilePlatform()`：判断是否运行于移动端。
  - `YesSteveModel.registerEventHandler(Object handler)`：直接向 YSM 模组总线注册监听器。
- **Molang 运行时只读视图（`com.elfmcys.ysm.api.molang.*`）**：
  - `MolangContextView<E>`：提供 `subject()`、`inputs()`（`MolangInputs`）与 `subjectSample()`（`SubjectSampleView`）。只在单次调用期间借用有效，不可留存、不可跨线程，且 `subject()` 须保持只读。
  - `MolangDeclarations.submit(String resource, URL origin, boolean compatible, String detail)`：`MANUAL` 模式提交准入回执（须在客户端模型服务启动冻结前调用）。
- **音频后端扩展（`com.elfmcys.ysm.api.client.audio.*`）**：
  - `AudioBackends.register(AudioBackend)`：全局单后端注册入口，必须在客户端模型服务启动冻结前注册。实现 `AudioBackend.play(PlaybackRequest)` 返回 `Accepted(Playback)` 或 `Rejected(reason)`，接收播放后由后端负责按块拉取 Opus 数据、响应控制与取消，并在 `terminal()` 完成前关闭所有已交付的 `Chunk`。

## 4. EntityComponent

`com.elfmcys.ysm.expression.host.EntityComponent<E extends net.minecraft.world.entity.Entity>` 是附属模组在 YSM 实体动画会话中挂载**逐实体状态**与**生命周期回调**的核心接口。每个 `(AnimatableEntity<E> owner, 声明类)` 在一次有效模型安装期内对应一个独立实例，用来承接跨帧计时、缓存采样或联动状态，并向同类的实例 `@MolangFunction` 提供数据。

### `@YsmEntityComponent`

用于向 YSM 的 Molang 引擎注册你自己的命名空间、函数与实体组件（`@Retention(RUNTIME)`，`@Target(TYPE)`，配套准入枚举为 `com.elfmcys.ysm.api.annotation.MolangAdmissionMode`）：

- `String value()`（必填）：默认 Molang 命名空间，须匹配 `[a-z][a-z0-9_]*`，且不能占用保留根（`ysm`、`math`、`query`、`ctrl`、`tlm`、`fn`、`v`、`c`、`t` 及语言关键字）。
- `String modId() default ""`：显式声明归属的 `modId`；留空时要求所在 JAR 恰好只声明了一个合法的 `modId`。
- `MolangDependency[] dependencies() default {}`：客户端启动时须全部满足才准入的前置模组版本依赖。
- `MolangAdmissionMode mode() default MolangAdmissionMode.AUTO`：
  - `AUTO`（默认）：自动生成 `Side.CLIENT` 的 checker 并完成自动准入。
  - `MANUAL`：不自动生成 checker，需要你在客户端模型服务启动冻结前，由独立的引导类手动调用 `MolangDeclarations.submit(resource, origin, compatible, detail)` 提交校验回执。

类必须是 `public` 非泛型类；如果不同类声明了重复函数名，或者不同 `modId` 争用同一个命名空间，冲突的类会全部被拒绝准入，不留占位符。

### 派生注解：`@MolangFunction`、`@MolangDependency`、`@MolangNullable`、`@DefaultValue`

- **`@MolangFunction`**（`@Target(METHOD)`，配套效果枚举为 `com.elfmcys.ysm.api.molang.MolangEffect`）：
  - `String value() default ""`：函数名（`[a-z_][a-z0-9_]*`，留空则取方法名小写）。
  - `String namespace() default ""`：覆盖组件默认命名空间。
  - `boolean alwaysOrigin() default false`：`false` 按当前求值主体（`SUBJECT`，方法必须为 `static`）；`true` 始终绑定来源主体与组件实例（支持 `static` 或实例方法）。
  - `MolangEffect effect() default MolangEffect.CONTEXT`：
    - `STABLE`：同表达式内可复用求值结果。
    - `CONTEXT`：不稳定查询，连续调用未必返回相同的值，如：随机数。
    - `ACTION`：触发某种事件或动作，如：音效。
  - `int minArgs() default -1` / `int maxArgs() default -1`：显式限制参数数量（`-1` 自动推断）。
  - **方法签名规则**：必须是 `public` 非泛型方法；首参可选为精确的 `MolangContextView<E>`（实例方法上的 `E` 必须和 `EntityComponent<E>` 的 `E` 完全一致）。参数支持三种形态：
    1. 固定标量参数（`boolean` / `int` / `float` / `String`）。
    2. `int argc` 后接固定参数和连续尾部 `@DefaultValue` 参数。
    3. `int argc` 后接固定前缀和变参尾数组（`boolean...` / `int...` / `float...` / `String...`，不能与 `@DefaultValue` 混用）。
  - **允许的返回值类型**：`void`、`boolean`/`Boolean`、`int`/`Integer`、`float`/`Float`、`String`、`net.minecraft.world.entity.Entity`（精确类型）、`FloatList`、`List<String | Entity | R>`，或 `public` 非泛型平坦 `record R`（字段仅限 `boolean` / `int` / `float` / `String`）。
- **`@MolangDependency(modId = "...", version = "...")`**：配合 `dependencies` 使用，`version` 遵循 Maven `VersionRange` 语法。
- **`@MolangNullable`**：只用于返回原始 `float`、`Entity` 或平坦 `record R` 的方法，把非有限浮点或 `null` 明确标为 typed missing（装箱类型 `Float`/`Integer`/`Boolean` 的 `null` 默认已经是缺失）。
- **`@DefaultValue("...")`**：配合 `int argc` 标在连续后缀参数上，用 Java 17 字面量字符串提供默认值。

### 实例化前提

要让 YSM 为匹配的实体实例化你的组件并驱动其生命周期钩子，声明类需要同时满足：

1. 使用 `@YsmEntityComponent` 标注，且为 `public` 非泛型类（顶层类或 `public static` 内部类）。
2. 实现 `EntityComponent<E>`（`E` 为具体的 `Entity` 子类型），并提供 `public MyComponent(AnimatableEntity<E> owner)` 构造器。
3. **至少声明一个非静态（实例）`@MolangFunction`**。如果类里所有 `@MolangFunction` 都是 `static`，YSM 不会实例化该组件，生命周期钩子也不会被调用。

### 最小可用示例

```java
@YsmEntityComponent(
    value = "myaddon",
    dependencies = { @MolangDependency(modId = "other_mod", version = "[1.2,)") }
)
public final class MyAddonComponent implements EntityComponent<Player> {
    private float accumulated;

    public MyAddonComponent(AnimatableEntity<Player> owner) {}

    @Override
    public void update(float previousTime, float currentTime, float partialTicks) {
        this.accumulated += Math.max(0.0f, currentTime - previousTime);
    }

    // 至少声明一个非静态 @MolangFunction，YSM 才会实例化本组件并调用生命周期钩子
    @MolangFunction(value = "elapsed_time", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float elapsedTime(MolangContextView<Player> ctx) {
        return this.accumulated;
    }

    @MolangFunction(value = "scale_value", effect = MolangEffect.STABLE)
    public static float scaleValue(int argc, float base, @DefaultValue("1.0f") float factor) {
        return base * factor;
    }
}
```

### 生命周期流转

```mermaid
flowchart TD
    A["模型全量安装：new MyComponent(owner)"] --> B["setRenderTarget(target)"]
    B --> C["进入求值窗口：beginEval(event)"]
    B -. 兼容换肤原地重绑 .-> B
    C --> D{"beginEval 是否抛异常？"}
    D -->|是| E["自行清理未完成借用，跳过本组件 endEval"]
    D -->|否| F{"是否为推进帧？"}
    F -->|否：纯观察或限帧复用| H["执行 Molang / 动画求值"]
    F -->|是| T1{"首次采样或实体 tick 推进？"}
    T1 -->|是| T2["tick(prevTick, currTick)"]
    T1 -->|否| U1{"首次采样或动画时间推进？"}
    T2 --> U1
    U1 -->|是| U2["update(prevTime, currTime, partialTicks)"]
    U1 -->|否| H
    U2 --> H
    H --> I["endEval()：按声明逆序释放当次借用"]
    E --> J["异常隔离：结束当前实体安装并回退"]
    I --> K{"会话是否继续有效？"}
    K -->|继续| C
    K -->|重载 / 卸载 / 实体退场 / 异常| L["会话失效：清除引用（无 close/destroy 回调）"]
```

### 五个钩子怎么用

| 钩子方法 | 什么时候调 & 要注意什么 |
| --- | --- |
| `setRenderTarget(ModelRenderTarget target)` | 构造后立刻调一次；之后玩家选了别的贴图会原地再调一次，用来重绑借用资源即可。 |
| `beginEval(AnimationEvent<?> event)` | 每次动画更新前调用。 |
| `tick(int previousTick, int currentTick)` | 只在实体 tick 后调用。首次采样跨度为 0；跳过多 tick 时合并成一次区间传入，不会逐 tick 补放。**注意虽然名字叫 tick，但未必在主线程上** |
| `update(float previousTime, float currentTime, float partialTicks)` | 只在推进动画进度时调用。首次采样跨度为 0；从限帧恢复时会一次性传入累计时间跨度。 |
| `endEval()` | 每次动画更新结束后调用。 |

### 开发时要守住的三条底线

1. **没有析构回调**：`EntityComponent` 刻意不提供 `close()` / `destroy()`，所以不要在组件里持有必须手动释放的原生资源或稀缺外部句柄。
2. **别默认自己在主线程**：虽然同一实体的钩子一定是串行执行的，但实际跑在哪个线程上并不固定——可能是**主/渲染线程**，也可能是**动画并行 worker 线程**或 **GUI 后台线程**。因此：
   - 千万不要在钩子里重入实体的公开生命周期方法（比如 `reset`、`retire`、切模等）。
   - `endEval()` 之后不要再留着 `AnimationEvent` 或 `MolangContextView` 的引用。
   - 不要假设 Minecraft 的 `Entity`、`Level` 或其他第三方模组 API 在 worker 线程上是线程安全的。
3. **异常只影响当前实体**：组件钩子或实例函数抛异常时，YSM 会把故障隔离在当前实体实例内并触发回退（玩家退回内置默认模型，载具/抛射物退回原版渲染），不会连坐撤销整个组件类的注册资格。

## 5. 近期计划能力

- **动画扩展能力**：开放主控制器状态接入与自定义硬编码/程序化控制器扩展（不局限于关键帧动画）。
- **资源扩展能力**：支持扩展模型清单和资源布局，使其完整接入容器打包、网络同步、烘焙与客户端内存资源生命周期。
- **渲染扩展能力**：补齐定位组与后处理等渲染扩展接入能力。
- **实体安装能力**：开放把 YSM 模型安装到非玩家实体的通用能力（类似旧版车万女仆模型替换）。
