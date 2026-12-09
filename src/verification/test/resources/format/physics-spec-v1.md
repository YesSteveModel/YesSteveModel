# CompiledPhysicsSpec Protobuf 黄金样本

`physics-spec-v1.textproto` 保存作者输入（`mixel.asset.model.data.PhysicsModel`）。`physics-spec-v1.bin` 由 `PhysicsSpecCompiler.compileSpec` 编译为 `ysm.baked.physics.CompiledPhysicsSpec` protobuf wire 格式得到，并同步复制到 C++ 测试夹具用于验证 Java Quickbuf 与 C++ `ylt::struct_pb` 跨端互通。

包含内容：

- **Header**：缺省重力 `(0, -9.81, 0)`、`dynamic_bone_count = 1`。
- **Bones（2 根，按烘焙前序）**：`root`（槽 0，无父骨）、`child`（槽 1，父槽 0，绑定位置 `(1, 1, 0)` m）。
- **Bodies（3 具）**：
  - Body 0：`MODE_0_BONE`，`root`，`NONE`，`group=2`，`mask=0x8001`，`non_collision_set=0`，`disable_when_hidden=true`。
  - Body 1：`MODE_1_PHYSICS`，`child`，`immobile_ref=root`，`CAPSULE(0.25, 0.75)`，`group=13`，`mask=0x1234`，`non_collision_set=7`，`linear/angular_decay_rate = ln(2) / ln(10000)`，`disable_when_hidden=false`。
  - Body 2：`MODE_1_PHYSICS`，无骨，`BOX(0.25, 0.375, 0.5)`，绕 X 轴 180°。
- **6DOF Joints（2 条）**：
  - Joint 0：`0 ↔ 1`，`SWING_TWIST` + `STIFFNESS` + `ANIMATION` + `disable_collisions=true`。
  - Joint 1：`1 ↔ 2`，`CONE` + `FREQUENCY` + `REST_POSE` + `disable_collisions=false`。
- **Distance Joints（1 条）**：
  - Distance Joint 0：`1 ↔ 2`，局部锚点 `(0, 0, 0)` 与 `(0, 0, 0)`，`min_distance=0.5`，`max_distance=2.0`，`FREQUENCY(3.0 Hz, 0.75)`，`disable_collisions=true`。
