# 复杂度地图

本目录梳理当前生产链路中无法从业务语义直接推导的非平凡协调机制，用于在改造复杂机制或做架构减法前速查：**为什么存在、删掉会炸什么、打破什么前提即可简化**。

本目录仅描述当前实现中的复杂度来源，不是兼容基线或决策权威：产品承诺以[产品决策树](../product-decisions/README.md)为准，外部格式与线协议以[标准文档](../standards/README.md)为准，详细设计以[架构设计](../architecture/README.md)与源码为准。任何重构若简化或移除了所列机制，同步更新对应条目即可。

## 域清单导航

| 域 | 标识 | 覆盖范围 | 清单 |
|---|---|---|---|
| Java 资产与页面 | `AP-*` | 输入冻结、分层验证、图像与音频转换、页面连续需求、preview 与 export | [java-assets-and-presentation.md](java-assets-and-presentation.md) |
| Java 模型、资源与网络 | `MN-*` | Catalog 发布、精确存储与回收、资源与音频生命周期、会话隔离、传输与状态同步 | [java-models-and-network.md](java-models-and-network.md) |
| Java 动画、绘制交接与扩展 | `AN-*` | 实体私有状态、异步汇合、多 pass 姿态、Molang 执行权限、顶点提交与扩展隔离 | [java-animation-and-integration.md](java-animation-and-integration.md) |
| Native 能力层 | `NR-*` | JNI 内存与错误边界、SIMD 热布局与 baked 缓存、并行渲染、归档借用、legacy 导入与音频 checkpoint | [native-capabilities.md](native-capabilities.md) |

## 跨子系统核心耦合

[AN-23](java-animation-and-integration.md#an-23-世界特效跨手部交接)追踪世界安装、正文借用和手部后合成的不同有效期，以及视图借用与目标持有的区别。[MN-27](java-models-and-network.md#mn-27-本地执行绑定与独立输入)解释共享程序为何仍须区分区域源码写入权。

[AP-11](java-assets-and-presentation.md#ap-11-世界特效的首次准备竞争)追踪 FULL 清单接入、后台暂存与驱动提交如何相互制约。[AP-12](java-assets-and-presentation.md#ap-12-本机多遍的工作图与跨手部保活)解释哪些临时图能复用。[NR-19](native-capabilities.md#nr-19-开发采集的延后收取)说明 GPU 时间戳比绘制借用活得更久的原因。

```mermaid
flowchart LR
    subgraph AP["AP 资产与展示"]
        AP_IN["AP-01/02/06/07 输入冻结、分层验证与准入"]
        AP_MEDIA["AP-03/09 图像与音频规范化"]
        AP_UI["AP-04/05/08 页面需求、预览与导出"]
    end

    subgraph MN["MN 模型、资源与网络"]
        MN_CAT["MN-01/02/03/31 目录快照、身份与授权"]
        MN_STORE["MN-05/22/24/28 存储边界、SQLite 与两池清理"]
        MN_RES["MN-06/07/17/18/19/20 资源 lease、Flight 与纹理发布"]
        MN_NET["MN-11/12/13/14/16/26 会话、传输调度与状态同步"]
        MN_AUD["MN-25/27/29/30 音频缓存、本地绑定与偏好缓冲"]
    end

    subgraph AN["AN 动画、输出与扩展"]
        AN_EVAL["AN-01/02/03/04 实体状态、异步汇合与多 pass"]
        AN_ACT["AN-05/06/20/21 动作门禁、声音与声明"]
        AN_OUT["AN-11/12 双路径顶点与成功提交"]
        AN_EXT["AN-09/10 扩展生成检查与加载隔离"]
    end

    subgraph NR["NR Native 能力层"]
        NR_IO["NR-11/12/13/17 归档借用与 legacy 解码投影"]
        NR_AUD["NR-14 Ogg 时间轴与不可变 checkpoint"]
        NR_BAKE["NR-04/05 SIMD 热布局与 baked 缓存"]
        NR_REND["NR-01/02/06/07/08/09/10/15/16 JNI、帧视图与并行输出"]
    end

    AP_IN -->|"staging 交付与精确读取"| MN_STORE
    AP_IN <-->|"archive 借用与 legacy 投影"| NR_IO
    AP_MEDIA -->|"统一音频时间轴"| NR_AUD
    AP_UI -->|"协调选择、会话与独立 lease"| MN_RES
    AP_UI -->|"预览拉取与管理补图"| MN_NET

    MN_CAT -->|"元数据激活与按需依赖"| MN_NET
    MN_NET -->|"校验后落盘与派生物复用"| MN_STORE
    MN_RES -->|"baked 缓存与独占索引"| NR_BAKE
    MN_AUD <-->|"首块准入与按需恢复"| NR_AUD

    MN_NET -->|"远端状态与 shared semantics"| AN_EVAL
    MN_AUD -->|"执行绑定与音频工作集"| AN_ACT
    MN_RES -->|"Ready target 与 lease 保活"| AN_EVAL

    AN_EVAL <-->|"帧视图借用与并行调度"| NR_REND
    AN_ACT -->|"消费驱动解码与播放"| NR_AUD
    AN_OUT <-->|"direct/fallback 缓冲与错误收口"| NR_REND
    AN_EXT -.->|"扩展 Molang 声明接纳"| AN_ACT
```

### 从作者声明追到穿戴结果

[AP-10](java-assets-and-presentation.md#ap-10-多根展开与声明身份) 的声明决定调用数，[NR-18](native-capabilities.md#nr-18-物理参数与骨输入的同步借用) 的槽决定各次提交写到哪里。[AN-22](java-animation-and-integration.md#an-22-安装初值与世界观察) 隔离不同玩家与来源。要让新值对已有观察者生效，还需沿 [MN-33](java-models-and-network.md#mn-33-轮盘确认与实际选择提交) 追到对方实际采用新选择。

### 高杠杆减法方向速查

- **同帧并行与等待收敛**（`AN-02`、`NR-09`）：Java 世界渲染窗内汇合输入已就绪实体任务已获条款允许，但帧尾成本与 native worker（`NR-09`）的 inline/并行收益仍待实测，同时需裁决 native 单次 draw 的 CPU fork-join（见 [Q-01](java-animation-and-integration.md#q-01)）。
- **归档字节所有权解耦**（`NR-11`、`AP-01`）：若归档提取改为直接交付调用方拥有的字节，可消除跨语言的复制时点耦合。
- **表示等价规则统一**（`MN-03`、`MN-05`、`AP-02`）：若产品层放弃 hash 身份的同源替代例外而统一要求字节精确匹配，可收敛身份与替代分支（代价是同源重封装增加下载流量）。
- **页面预览与发布预算精简**（`AP-05`、`MN-13`、`MN-19`）：实测 3D 卡片选模收益、帧预算放宽与宿主上传耗时后，可独立评估是否简化独立 GUI 准备、超帧分片或延后发布队列。
- **未证实历史补偿核验**（`AN-08`、`NR-03`）：并行旋转混合补丁与 mimalloc 生命周期补偿分别依赖 [Q-06](java-animation-and-integration.md#q-06) 与 [Q-02](native-capabilities.md#q-02) 的实证结论，证实前提失效后可直接移除。
