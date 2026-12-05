# Lume 语法参考 v0.1

## 0. 文件与约定

- 源文件后缀：`.lux`
- 编码：UTF-8
- 缩进：**只用 4 空格**，tab 直接编译错误
- 换行：`\n`（`\r\n` 自动归一）
- 注释：`#` 到行尾
- 标识符：`[A-Za-z_][A-Za-z0-9_]*`
- 关键字：`if else for in match struct var let type return true false nil`

---

## 1. 词法

### 1.1 字面量

```lume
42              # 整数（i64 推断）
3.14            # 浮点（f64 推断）
"hello"         # 字符串
"a\nb\t\"c\""   # 转义：\n \t \\ \"
true            # 布尔
false
nil             # 空值
```

### 1.2 运算符（按优先级从低到高）

| 优先级 | 运算符 | 结合性 |
|---|---|---|
| 1 | `\|\|` | 左 |
| 2 | `&&` | 左 |
| 3 | `==` `!=` | 左 |
| 4 | `<` `<=` `>` `>=` | 左 |
| 5 | `+` `-` | 左 |
| 6 | `*` `/` `%` | 左 |
| 7 | 一元 `-` `!` | 右 |
| 8 | `()` `[]` `.` | 左（后缀） |

### 1.3 缩进块规则（硬约束）

- 块由**行尾 `:`** 引入
- 下一行必须 INDENT（比当前多 4 空格）
- 块结束靠 DEDENT（缩进回退）
- 空行不产生 INDENT/DEDENT
- 缩进不匹配 → 编译错误

---

## 2. 绑定

### 2.1 不可变绑定（默认）

```lume
x = 42
name = "lume"
```

### 2.2 可变绑定（显式 `var`）

```lume
var y = 0
y = y + 1
```

### 2.3 类型标注（可选）

```lume
let z: f64 = 3.14
var count: i64 = 0
```

> **规则**：默认不可变，`var` 是唯一的可变标记。不存在 `const` / `final` / `mutable` 同义词。

---

## 3. 函数

### 3.1 单表达式糖（无显式返回类型）

```lume
add = (a: i64, b: i64) -> a + b
```

约束：
- `->` 后是**单个表达式**
- **不能**带显式返回槽
- 同一行内完成，不引入 INDENT

### 3.2 多语句块（显式返回槽）

```lume
fill = (buf: Ptr<f32>, value: f32) -> (buf: Ptr<f32>):
    for i in 0..buf.len:
        buf[i] = value
    buf
```

规则：
- `->` 后是 `(name: Type, ...)` 返回槽
- 必须跟 `:` + INDENT 块
- 块的**最后一个表达式**是返回值（`Block.tail`）
- 返回槽名在函数体内可视，但函数体必须用 `tail` 表达式产出值

### 3.3 位置即权限

- **参数位**（`()` 内）：只读
- **返回位**（`->` 后）：可写

不引入 `mut` / `&` / `&mut` / `ref` / `out`。需要原地修改时，把目标放返回位：

```lume
increment = (x: Ptr<i64>) -> (x: Ptr<i64>):
    x[0] = x[0] + 1
    x
```

### 3.4 零返回 / 无返回

```lume
log = (msg: str) -> ():
    println(msg)
```

`()-> ()` 表示无返回值，函数体最后一行为语句即可。

### 3.5 效果标注 ✅

```lume
load = (path: str) -> (content: str) !io:
    read_file(path)

saxpy = (n: u32, a: f32, x: Ptr<f32>, y: Ptr<f32>) -> () !gpu:
    ...
```

效果标注出现在 `-> (...) ` 之后、`:` 之前。多个效果用 `!io !gpu` 并列。**纯函数无标注**。

> Parser 已解析；语义阶段做效果传播：调用了带效果的函数必须在签名中声明对应效果。

---

## 4. 表达式

### 4.1 `if` 表达式

```lume
grade = if score >= 90:
    "A"
else if score >= 80:
    "B"
else:
    "C"
```

规则：
- `if` 本身是表达式，块尾值即结果
- `else if` 与 `if` **同级缩进**（DEDENT 到 `if` 所在列）
- `else` 分支可以是 `if` 或 `:` 块

### 4.2 `match` 表达式

```lume
result = match op:
    Add => a + b
    Sub => a - b
    _ => 0
```

规则：
- 每个 arm：`pattern => expr`
- pattern 支持：`Ident`（变量绑定）、`_`（通配）、整数字面量、字符串字面量、
  `(p1, p2, ...)` 元组模式、`Struct { field: p, ... }` struct 模式
- struct/tuple 模式在 MLIR 侧用 `llvm.extractvalue` 逐字段解构并绑定变量，
  `@repr(C)` 字段自动做宽度适配；arm 体引用解构出的变量即可
- 穷尽性检查：字面量分支需以通配/绑定分支兜底；`bool` 的两个字面量齐全也算穷尽
- arm 体是**单表达式**，不支持 arm 内多语句块（v0.1 约束）

### 4.3 `for` 表达式

```lume
squares = for x in 0..10:
    x * x
```

```lume
a = Array[10, 20, 30, 40]
total = 0
for x in a:
    total = total + x        # x 绑定到 memref.load 取出的元素，循环变量类型 T
```

规则：
- 迭代对象支持 `Range`（`a..b`）与 `Array<T>`
- 数组迭代等价于 `for i in 0..N`，循环变量通过 `memref.load a[i]` 现场取元素，不做拷贝
- 累加器语义：函数返回槽（或循环前绑定的同名变量）接到 `iter_args`，块尾值 yield
- `@unroll` 与常量边界自动 `affine.for` 对数组迭代同样生效（数组长度编译期已知）

### 4.4 块表达式

```lume
value = :
    a = 1
    b = 2
    a + b
```

> 块表达式已接入 Parser，可出现在任意表达式位置。

### 4.5 调用与成员访问

```lume
f(a, b)
obj.field
arr[i]
obj.method(x)
```

后缀可链式：`a.b(c)[d].e`。

**数组下标边界检查（默认开启）**：`arr[i]` 默认发射 `cf.assert(0 <= i < len)`，越界时
LLVM IR 里 `puts + abort()`（SIGABRT），不再静默读越界内存。注：`puts` 走全缓冲 stdout，
`abort()` 不会 flush，故诊断文本可能丢失，但进程一定被拦截。编译期能证明安全时
**自动消除该检查**（不产生任何运行时开销），两类可证明场景：
1. 整数字面量下标，且与数组静态长度编译期比较合法（如 `len=3` 时的 `a[2]`）；
2. 常量边界 `for i in 0..N` 的归纳变量，当 `i` 的范围落在 `[0, len)` 内且变量未被重绑。

CLI 用 `--no-bounds-check` 可全局关闭检查（适合已由调用方保证下标合法的热路径）。
`examples/bounds_check_showcase.lux` 同时覆盖三类下标，固化进 `verify.sh` 第 20 组断言。

### 4.6 范围

```lume
0..10        # 左闭右开
0..=10       # 左闭右闭
```

### 4.7 数组、归约与切片 ✅（阶段一 + 阶段二）

```lume
a = Array[1.0, 2.0, 3.0]     # 数组字面量，元素类型必须一致
b = a + 1.0                  # 标量广播，逐元素 -> [2.0, 3.0, 4.0]
c = a + Array[10.0, 20.0, 30.0]  # 等长数组逐元素相加
x = c[1]                     # 索引读取（memref.load）
d = a * 2.0 - 1.0            # 可链式，+ - * / 均已发射 linalg.generic

s = array.sum(a)             # 全数组归约 -> f64，发射 reduction linalg.generic
m = array.mean(a)            # 全数组均值 -> f64（整数数组也转 f64）
dot = array.dot(Array[1,2,3], Array[4,5,6])  # i64 点积 -> 32，下沉 Zig SIMD 热路径
v = a[1:3]                   # 左闭右开切片，memref.subview 零拷贝（不复制元素）
y = v[0] + array.sum(v)      # 切片结果可继续参与索引、逐元素运算与归约
```

规则：
- 字面量写成 `Array[...]`；元素类型须一致，限标量 `i32/i64/f32/f64/bool`
- `Array<T> op Array<T>` 要求等长且元素类型一致；`Array<T> op 标量` 广播
- 编译期拒绝元素类型不一致、长度不一致（emitter 侧）、非数值标量广播
- 发射为一维 `memref<NxT>` + `linalg.generic`（`#map1d`/`#map0d`），降级管线用
  `convert-linalg-to-loops` 转 `scf.for` 后并入 LLVM IR
- `array.sum/mean` 只接受数组，返回标量（`sum` 保留元素类型，`mean` 统一 `f64`）；
  发射 `iterator_types = ["reduction"]` 的 `linalg.generic`，零值写入 0D memref 后读回
- `a[l:r]` 左闭右开，**阶段二要求边界为整数字面量**，越界或空区间编译期报错；
  发射 `memref.subview`，只改 offset/size/stride，不拷贝数据
- `array.vadd(a, b)` / `array.vmul(a, b)`（阶段三）：等长数组向量化逐元素加/乘，发射
  `vector.transfer_read` + `arith.*` on `vector<NxT>` + `vector.transfer_write`，由 pipeline 的
  `convert-vector-to-llvm` 生成 LLVM 向量 `load/add/mul`（实测 `<4 x i64>`）；**暴力枚举式的
  逐元素组合直接搭车受益**
- `array.iadd(a, b)` / `array.imul(a, b)`（原地运算）：等长同类型数组逐元素加/乘，**结果直接写回 `a` 的 buffer，不新分配 memref**。发射 `linalg.generic` 时把 `a` 同时列为 `ins[0]` 与 `outs[0]`，返回的 SSA 就是 `a` 自身（memref 引用语义）。适合 `a = a + b` 这类热路径，避免临时数组与堆分配；语义要求 `a` 之后不再依赖旧值
- `array.sin(a)` / `array.cos(a)` / `array.exp(a)` / `array.log(a)` / `array.sqrt(a)`（SLEEF 批量数学）：只接受 `Array<f64>`，**原地写回并返回同一数组**（零分配）。emitter 用 `memref.extract_aligned_pointer_as_index` 取连续 buffer 地址，经 `llvm.inttoptr` 转成 `!llvm.ptr` 后调用 `lume_math_*_batch8`；runtime 按 AVX-512 → AVX2 → libm 标量逐级回落。数组长度非 8 倍数时由 runtime 处理尾部
- `array.dot(a, b)`（数组热路径下沉 Zig）：只接受两个**等长 `Array<i64>`**，返回 `i64`。与 `sum` 的 `linalg.generic` 标量降级不同，emitter 直接把两个 memref 的连续 buffer 交给 runtime 的 `lume_array_dot_i64`，Zig 用 4 路 i64 SIMD 乘加 + 尾部标量处理。静态长度不等在 emitter 报错；`examples/array_dot_showcase.lux` 覆盖 7 元素（SIMD + 尾部）与 4 元素（单 SIMD 块），结果 198
- 阶段三未采用 MLIR 23 的 `linalg-vectorization` pass：CAPI 未注册该 pass，且
  `transform-interpreter` 的 sequence 残留无法翻译到 LLVM IR；改为 emitter 直发 vector op，
  更可控且不影响阶段一/二的 linalg.generic 路径
- 阶段四（GPU 数组参数 / StringZilla `Strs`）仍是规划中

---

## 5. 类型

### 5.1 内置类型

| 类型 | 说明 |
|---|---|
| `i32` `i64` | 有符号整数 |
| `f32` `f64` | 浮点 |
| `bool` | 布尔 |
| `str` | 字符串 |
| `()` | 无值 / 无返回 |
| `Ptr<T>` | 指针 |
| `Array<T>` | 一维数组（阶段一：标量元素，逐元素运算 ✅） |

### 5.2 类型构造

```lume
Ptr<f32>
Array<f32>              # 一维数组（字面量 Array[...] + 逐元素运算已实现）
Vec3                    # 用户 struct
Tensor<f32>             # 泛型（语法已定，语义待实现）
```

### 5.3 `struct`

```lume
struct Vec3:
    x: f32
    y: f32
    z: f32
```

规则：
- 字段一行一个，`name: Type`
- 无方法（方法通过自由函数 + 第一参数实现）
- 构造：`Vec3 { x: 1.0, y: 2.0, z: 3.0 }`（规划中）

### 5.4 ABI 布局标注 ✅（语法层）

```lume
@repr(C)
struct GpuParams:
    n: u32
    alpha: f32
```

`@repr(C)` 保证字段按 C ABI 布局，用于 FFI / GPU 边界。

---

## 6. 标注（Annotations）

| 标注 | 位置 | 含义 | 状态 |
|---|---|---|---|
| `@repr(C)` | struct 前 | C ABI 布局 | ✅ 语法与位置校验（布局落地待后续） |
| `@c_abi` | 函数前 | 声明外部 C 函数 | ✅ 发射 `func.func private` |
| `@gpu.kernel` | 函数前 | GPU kernel 入口 | ✅ 强制 `!gpu` 效果标注 |
| `@unroll` | `for` 前 | 提示编译器完全展开循环 | ✅ 常量边界发射 `affine.for` 并全展开 |

### 6.1 FFI 声明 ✅

```lume
@c_abi
cudaMalloc = (ptr: Ptr<Ptr<void>>, size: usize) -> (err: i32)
```

无 `extern "C"` 块，标注 + 签名即声明。

### 6.2 GPU kernel ✅（语法层）

```lume
@gpu.kernel
saxpy = (n: u32, a: f32, x: Ptr<f32>, y: Ptr<f32>) -> () !gpu:
    i = thread_id()
    if i < n:
        y[i] = a * x[i] + y[i]
```

`thread_id()` 是内建函数，`!gpu` 效果标注强制声明。

### 6.3 循环展开提示 `@unroll` ✅

```lume
sum_squares = () -> (total: i64):
    total = 0
    @unroll for i in 0..8:
        total = total + i * i
    total
```

循环是否走 `affine.for` 由前端按边界决定，**`@unroll` 只是强制信号**：

- Range 两端都是**字面量**（闭区间 `..=` 上界在编译期 +1）且 `trip count <= 16` 时，自动发射 `affine.for`，无需标注。pipeline 执行 `affine-loop-unroll{unroll-factor=-1}` 全展开，再由 `lower-affine` 降级回 scf。
- `@unroll` 让任意正数 trip count 都走 `affine.for` 并全展开（用于明确知道循环适合展开的场景）。
- `trip count > 16` 且无 `@unroll` 时退回 `scf.for`，避免把大循环炸成上千条指令；边界是变量或运行时表达式时同样退化为 `scf.for`。
- 语义与手写循环完全一致：展开只改变 IR 形状，不改变结果。

这是给 MLIR 优化器的"接线"信号，让 `affine-loop-unroll` 等现成 pass 能看见并抓住循环；不需要为枚举循环自己写优化算法。`affine-super-vectorize` 对当前标量循环没有有效产出，暂不接入；类 NumPy 的 `linalg` 管线落地后，逐元素数组运算会自动获得向量化收益，无需逐处标注。

---

## 7. 模块与顶层

顶层只允许三种声明：

```lume
# 1. 函数声明（IDENT = (params) -> ...）
add = (a: i64, b: i64) -> a + b

# 2. 顶层绑定（IDENT = expr）
PI = 3.14159

# 3. struct
struct Vec3:
    x: f32
    y: f32
    z: f32
```

> **规则**：顶层 `IDENT = ...` 的判定靠 lookahead——`=` 后是 `(` 且括号内是 `)` 或 `IDENT :` → 函数；否则绑定。这条规则已在 Parser 的 `isFunctionLike()` 实现。

**数组内存对齐**：所有数组 buffer（字面量 / 逐元素运算输出 / 向量 vadd·vmul 输出）统一 `memref.alloca() {alignment = 64}`，全局数组常量用 `memref.global ... {alignment = 64}`，降级后 LLVM IR 是 `alloca ... align 64` / `@x_data = private constant ... align 64`。64 字节 = AVX-512 一个 cache line，让向量 load/store 落在自然边界，配合 SIMD 数学与向量化逐元素运算。

**顶层数组常量**：`a = Array[10, 20, 30]` 发射成 `memref.global "private" constant @a_data : memref<3xi64> = dense<[10, 20, 30]> {alignment = 64}` + 一个返回 `memref.get_global` 的 `@__lume_const_a()`。**不能**用 `memref.alloca` 在函数栈帧构造再返回——描述符会在 `func.call` 返回后悬空，后续调用复用同一栈区会覆盖数据（曾导致 `a[2] + (a+b)[2]` 得 36 而非 63）。只有元素全是字面量（整/浮点/布尔）的数组走静态存储；含表达式元素时回退旧路径，仅适用于只读场景。`examples/global_array_showcase.lux`=63 固化进 `verify.sh` 第 21 组断言。

---

## 8. 已实现 vs 规划中（速查表）

| 特性 | 语法 | Parser 状态 |
|---|---|---|
| 不可变/可变绑定 | `x = 1` / `var y = 0` | ✅ |
| 类型标注绑定 | `let z: f64 = 3.14` | ✅ |
| 单表达式函数 | `f = (a: i64) -> a + 1` | ✅ |
| 多语句函数 + 返回槽 | `f = (a: i64) -> (b: i64):` | ✅ |
| `if` 表达式 | `if c:` / `else if` / `else:` | ✅ |
| `match` 表达式 | `match x:` / `p => e` | ✅（穷尽性检查） |
| `for` 表达式 | `for x in 0..10:` / `for x in Array[...]` | ✅（Range + Array） |
| 调用 / 字段 / 索引 | `f(a).b[c]` | ✅（含数组 `memref.load`） |
| `struct` | `struct T:` | ✅ |
| 泛型类型语法 | `Array<f32>` | ✅（Array 已实现逐元素） |
| 数组字面量 / 逐元素运算 | `Array[1,2,3] + 1` | ✅（阶段一，`linalg.generic`） |
| 效果标注 | `!io` / `!gpu` | ✅（含传播检查） |
| `@repr(C)` | struct 前 | ✅（语法/位置校验，布局待落地） |
| `@c_abi` | 函数前 | ✅（可无函数体） |
| `@gpu.kernel` | 函数前 | ✅（强制 `!gpu`） |
| 块表达式 `: ...` | `v = :` | ✅ |
| struct 构造 | `T { x: 1 }` | ✅（`llvm.insertvalue`） |
| `match` 穷尽性 | — | ✅ |
| 模式匹配扩展（tuple/struct） | `Vec3 { x: a, ... }` | ✅（`llvm.extractvalue` 解构） |
| 闭区间 Range | `0..=n` | ✅ |
| 早期 return | `return expr` | ✅（发射 `cf.br` 到统一出口块） |

---

## 9. 完整示例（覆盖已实现语法）

```lume
# 常量与绑定
PI = 3.14159
var counter = 0

# 单表达式函数
add = (a: i64, b: i64) -> a + b

# 多语句函数 + 返回槽 + for + if
sum_squares = (n: i64) -> (total: i64):
    total = 0
    for i in 0..n:
        total = total + i * i
    total

# 条件表达式
classify = (x: i64) -> (label: str):
    label = if x > 0:
        "positive"
    else if x < 0:
        "negative"
    else:
        "zero"
    label

# match
describe = (n: i64) -> (s: str):
    s = match n:
        0 => "zero"
        1 => "one"
        _ => "many"
    s

# struct
struct Vec3:
    x: f32
    y: f32
    z: f32

# 使用 Ptr 和索引
fill = (buf: Ptr<f32>, value: f32) -> (buf: Ptr<f32>):
    for i in 0..buf.len:
        buf[i] = value
    buf
```

---

## 10. FFI 与 GPU：一等公民

### 10.1 统一 GPU 运算语法

GPU 调用**只有一种写法**，与后端无关：

```lume
@gpu.kernel
scale = (x: i64, k: i64) -> (r: i64) !gpu:
    x * k

answer = () -> (r: i64) !gpu:
    r = gpu scale(7, 6)      # 唯一语法：gpu <kernel>(<args>)
    r
```

规则：

- `gpu` 前缀只能作用于具名函数调用；kernel 参数最多 4 个标量（f32/f64 按位传入 i64）。
- 调用方必须声明 `!gpu` 效果；语义分析会沿调用链传播并检查，漏标会直接报错。
- 运行时按 **CUDA → oneAPI → Vulkan** 顺序探测可用库，选中第一个；全部缺失时自动 CPU 回落到同一个 kernel，源码不需要改。
- 因此 `!gpu` 的语义是**“可能使用 GPU 加速”**，不是“必须在 GPU 上执行”；无可用 GPU 时函数仍会在 CPU 上正常返回，不会因效果标注而报错。
- `LUME_GPU_DISABLE=all` 可强制关闭探测，用于测试 CPU 回落路径。
- 不要求构建机或运行机安装 CUDA / oneAPI / Vulkan；没有库时只是没有硬件加速，编译与执行照常。

### 10.2 FFI 声明

`@c_abi` 函数只有签名、没有函数体，语义上对应外部 C 符号：

```lume
@c_abi
putchar = (c: i64) -> (r: i64)
```

调用时由 MLIR 发射成 `func.func private` + `func.call`，JIT 通过 ExecutionEngine 加载
`liblume_rt.so` 解析符号。Kotlin 侧也可以通过 `LumeRt.bind()` 一次绑定、
`LumeRt.call()` 多次调用——绑定阶段完成 `dlsym` 与 `ffi_prep_cif`，热路径只有一次
`ffi_call`，没有字符串查找或反射。

### 10.3 数学、日志与 ABI

- 数学函数优先复用系统 `libm`（exact 档）与 LLVM 内建（fast / 4 路向量 batch 档），
  Lume 层不做算法重写；此外 runtime 提供 SLEEF 的 8×f64 批量数学档
  （`lume_math_{sin,cos,exp,log,sqrt}_batch8`，AVX-512/AVX2 真 SIMD，缺库自动回落 libm），
  已通过 `array.sin/cos/exp/log/sqrt(a)` 内建暴露到语言层（见 4.7 节）。
  `--runtime-info --json` 里的 `math_backend` 可取 `sleef-avx512` / `sleef-avx2` / `none`。
- 日志采用 zerolog 风格：热路径只做两次 memcpy + 一次 release store 写入 SPSC 环，
  后台线程格式化后通过 C ABI 回调交给宿主；环满时丢事件并递增 `lume_log_dropped_count()`，生产者绝不阻塞。
- ABI 版本由 `LUME_RT_ABI_VERSION` / `lume_rt_abi_version()` 校验；JVM 与 Kotlin/Native 启动时都会检查。
- `--runtime-info --json` 输出单行 JSON；native 版通过 cinterop 直连 C ABI，不使用 Panama。
- 完整 C ABI 见 `ffi/headers/lume_abi.h`，实现见 `core/native/lume_rt.zig`。

### 10.4 字符操作（`str.*`）✅

字符操作统一走 **StringZilla**，不自己写扫描循环：

```lume
pos   = str.find("hello lume", "lume")      # 首次出现，未找到 -1
last  = str.rfind("abcabc", "abc")          # 最后一次出现
times = str.count("banana", "ana")          # 计数允许重叠
same  = str.equal("lume", "lume")           # bool（字节精确）
isame = str.iequal("Ä", "ä")                # bool（Unicode 大小写无关）
ord   = str.compare("abc", "abd")           # -1 / 0 / 1
pre   = str.starts_with("hello lume", "hello")  # bool
suf   = str.ends_with("hello lume", "lume")     # bool
chars = str.utf8_count("你好")               # 码点数（不是字节数）
glyph = str.grapheme_count("👨‍👩‍👧‍👦")          # 可见字符数（UAX #29 字素簇）= 1
words = str.word_count("hello world")        # 词边界段数 = 3（空白也算一段）
sent  = str.sentence_count("One. Two! Three?")  # 句子边界段数 = 3
h     = str.hash("lume", 0)                 # 第三参数是 seed
sum   = str.bytesum("A")                    # 校验和
lower = str.to_lower("HeLLo")               # ASCII 小写 -> "hello"
upper = str.to_upper("HeLLo")               # ASCII 大写 -> "HELLO"
```

- 偏移/长度按**字节**计，返回 `i64`；`equal / iequal / starts_with / ends_with` 返回 `bool`，`compare` 返回 `i64`。空前缀/后缀视为匹配，长于文本时返回 `false`。
- `iequal` 用 StringZilla 的 `utf8_uncased order` 做 Unicode 大小写无关比较（ASCII `A-Z/a-z` 与 Latin-1 扩展如 `Ä/ä` 都按 Unicode fold 逐码点比较）。它**不改变字符串长度**，因此 `ß ↔ SS` 这类一对多折叠不在覆盖范围；需要真折叠时仍用 `to_lower/to_upper` 的 ASCII 版或后续 Unicode fold 内建。
- `grapheme_count` 用 StringZilla 的 UAX #29 字素簇内核：组合序列（`e` + 组合重音）和 ZWJ emoji 序列各算 **1** 个可见字符，所以 `grapheme_count("👨‍👩‍👧‍👦") = 1` 而 `utf8_count("👨‍👩‍👧‍👦") = 7`（码点数）。`word_count` 同样按 UAX #29，但**空白也是一个段**，故 `"hello world" = 3`（词、空格、词）；它不等于自然语言意义的「词数」。三者都返回 `i64`。
- `sentence_count` 走同一个 UAX #29 句子边界内核，句末空白并入前一段：`"One. Two! Three?" = 3`，`"你好。世界！" = 2`，空串 = 0。缩写（如 `Dr.`）按 StringZilla 当前规则处理，不做额外词典例外；返回值同样是 `i64`。
- `str` 内建只接受 `str` 类型参数；字符串字面量直接用全局数组长度，其他 `str` 值通过 `@lume_str_len` 取长度。
- `to_lower/to_upper` 只做 ASCII（`A-Z/a-z`）转换；运行时把输入拷贝到 4 个轮换静态 buffer 后原地转换，返回指针仅在下一次转换前有效（非线程安全，与 `lume_rt_error` 同约定）。Unicode 大小写折叠仍是 WIP。
- 实现位于 `core/native/lume_rt.zig`（`lume_str_*` C ABI）、`core/native/lume_stringzilla_shim.c`（StringZilla header-only serial/SWAR 内核）与 `core/native/vendor/stringzilla/`（v6 源码，含 SIMD dispatch）。
