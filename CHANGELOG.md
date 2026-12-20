# 更新日志 / Changelog

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号采用「主.次.修订.补丁」四段。

This file is written in Chinese. Each version starts with a one-line English summary.

## [0.3.2.12] — 2026-12-20

*Renamed to PinPan. No gameplay changes.*

### 变更

- 模组改名为 PinPan（原 MapFrame3D）。内部标识仍为 `mapframe3d`，已有的配置、缓存和已放置的沙盘不受影响。
- 最低 NeoForge 版本要求从 21.1.262 下调到 21.1.248。

## [0.3.2.11] — 2026-12-20

*4× base zoom, a separate 3D view of the targeted board and pipelined reads during panning.*

- 激光笔基础倍率调到 4 倍。第一人称命中时默认在小窗中重绘沙盘，显示 3D 标记。关闭 `pointerOptical` 可恢复屏幕取样。
- 平移时提前读下一批新区块，扩大粗网格的读取窗口。功能条旁即时提示输入方向，底部显示区块和网格准备进度。
- `/mf3d_export` 新增放大窗重绘帧数、额外面数，以及平移到区块收齐、粗网格齐备的时间。

## [0.3.2.10] — 2026-12-20

*Revised board controls, movable pointer magnifier, and faster updates when panning or removing a tile.*

### 变更

- Alt+滚轮选择高度、水平或居中。Ctrl+滚轮调高度或沿玩家朝向平移，居中用右键确认。普通滚轮仍然切换快捷栏。
- 激光笔放大窗在整帧结束时合成，Shift+V 可切换四角并保存位置。提前渲染手部时也会检查本帧的瞄准位置。
- 平移时优先推送新区域缺少的区块。拆板后先用较粗的网格更新剩余地图，再恢复到当前距离对应的精度。
- `/mf3d_export` 可查看最近一次平移和拆板的客户端耗时，以及放大窗的绘制记录。

## [0.3.2.9] — 2026-12-20

*Continuous board panning, pointer zoom in either hand, memory reporting and board controls.*

### 变更

- 整盘平移时保留上一次画面和命中坐标，新区域完整就绪后一起切换。
- 持激光笔时即使没有瞄准地形也能看到放大窗。放大窗独立取样，兼容主副手。
- `/mf3d_export` 增加 `current.memory`，分项报告客户端沙盘占用。
- 对准底板后用 Alt+滚轮选择功能，滚轮调节，Home 将整盘居中。原有 Ctrl 快捷键保留。
- 拆盘时掉落当前区域的地图。区域改变后创建新地图，保留原地图的其他副本。

## [0.3.2.8] — 2026-12-19

*Board water face culling, frustum culling, snapshot version header.*

### 变更

- 沙盘里的水面按朝向剔除看不见的背面，阴影遍保持完整。
- 加入视锥剔除：不在视野内的段提前跳过。
- 大块的透明层改为后台展开、分帧上传。
- 切换细节档位时，如果很快又切回去，排队中的磁盘读取会被取消。
- 快照文件头写入模组版本号和失效代次。旧版本写出的快照会被自动拒读并在后台重建，不需要手动删除缓存。

### 修复

- 修正首次显示后从最细档切到中间档时整盘表面被重新烘焙一次的问题。

## [0.3.2.7] — 2026-12-19

*Pointer magnify window, LOD3/4 prefill, snapshot versioning.*

### 新增

- 沙盘激光笔的放大与框选窗口，按 V 开关，倍率随距离自适应，可乘以 `pointerMultiplier`。
- 新增两档更粗的细节级别（LOD3、LOD4），供服务端向新到的观察者预填充粗略地形，由 `previewLevel` 控制。

### 变更

- 快照开始携带写入方的版本信息。

## [0.3.2.6] — 2026-12-18

*Ctrl+Arrow pan direction fix.*

### 修复

- 修正 Ctrl+方向键平移的方向与玩家面向相反的问题。

## [0.3.2.5] — 2026-12-18

*Missing chunks fix, shader water material matching.*

### 修复

- 修正部分区块因为方块实体无法生成更新数据而永远收不到、导致沙盘缺块的问题。无法安全生成的方块实体按类型记录一次 `MF3D_ENTITY_SKIPPED` 后跳过，其余地形照常送达。
- 水面光影材质的匹配扩展到解压文件夹形态的 Complementary 光影包。

## [0.3.2.4] — 2026-12-18

*Hollow-face and chunk-sync fixes, export counters.*

### 修复

- 修正沙盘不在最细档时出现镂空面的问题。
- 修正快速开关界面后部分区块永久缺失的问题。
- 修正多块沙盘的细节档位互相串扰的问题。

### 变更

- `/mf3d_export` 补上贴图精度、快照命中和透明面等计数。
- 在开启背面剔除的渲染通道中减面。
- 新增试验选项 `shaderWater`：在支持的光影包下让水面使用静态水材质。

## [0.3.2.3] — 2026-12-18

*Board completion, shell hull, texture downsampling.*

### 变更

- 板完成度：扩展板与邻板的连接面要等整板完成到一定程度后才去掉。
- 分档构筑：各细节级别的网格分开构建。
- 成壳：沙盘只保留外壳，封闭的内部空腔不再绘制。
- 按盘合批：同一块板的兼容图层合并提交。
- 贴图下采样与切片烘焙，降低贴图占用。

## [0.3.2.2] — 2026-12-17

*LOD snapshots on disk.*

### 新增

- 三档细节级别的网格写入磁盘。切换档位不再重新编译。
- 首次显示先出最粗的一档，再逐步细化。

## [0.3.2.1.2] — 2026-12-17

*Multi-board fixes.*

### 修复

- 多图沙盘的若干显示问题修复。

## [0.3.2.1.1] — 2026-12-17

*Multi-board water and seam fixes.*

### 修复

- 修正附加地图的水面不可见的问题。
- 修正取走一张地图后，剩余部分的边界不重新生成、留下透明洞的问题。

## [0.3.2.1] — 2026-12-16

*Runtime export, multi-board sand tables.*

### 新增

- 游戏内命令 `/mf3d_export`，导出渲染计数、帧时间与当前场景。

### 变更

- 多图沙盘统一渲染：沙盘拥有稳定的标识，服务端向客户端同步成员清单；接缝处的面被剔除，透明面按整盘排序，绘制调用次数大幅减少。

## [0.3.1] — 2026-12-15

*First public rewrite: miniature sand tables.*

全新重写。此前的实验版本不再保留。

### 新增

- 已填充的地图可以铺在地上变成一格宽的微缩沙盘。
- 对准沙盘按 Ctrl+滚轮切换显示的层。
- 服务端按观察者推送区块，客户端缓存快照，读取远处地形不会生成区块。
- 三档细节级别，按相机距离自动选择。
- 双端联机与单人世界均可使用。

### 修复

- 关闭光影时沙盘全黑。
- 水面等液体顶点坐标偏移。
- 半透明面的排序。
- 沙盘静止：水面与树叶不再逐帧变化。

## [0.1.0] — 2026-12-13

*Initial prototype.*

最早的实验版本，已被 0.3.1 取代。
