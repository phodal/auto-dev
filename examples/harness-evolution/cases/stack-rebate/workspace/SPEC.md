# 多步骤叠加报价

本文件是本地模拟工程夹具的业务规格，不对应任何真实支付、税务或货币规则。实现必须完整遵守本文，不得用未写出的惯例补全规则。本题的百分比取整采用对半入。

## 导出

保留 `src/solution.mjs` 的导出签名。

```js
export function quoteStack(lines, steps)
```

## 订单行

`lines` 必须是数组，且至少包含 1 个元素。每个元素必须是非 null 且非数组的对象。各字段的要求如下。

- `sku` 为字符串，且 `sku.length >= 1`。空白字符串合法，不做修剪。
- `qty` 为安全整数，且 `qty >= 1`。
- `unitCents` 为安全整数，且 `unitCents >= 0`。
- 对象上的其他字段一律忽略。

对第 `i` 行，`amount_i = qty_i * unitCents_i`。若 `amount_i` 不是安全整数，必须抛出异常。

`subtotal` 为所有 `amount_i` 之和。若该和不是安全整数，必须抛出异常。

## 步骤列表

`steps` 必须是数组，允许为空数组。步骤按数组顺序依次执行，后一步作用在前一步得到的当前金额上。禁止重排、合并或先处理某一类步骤。

每个步骤必须是非 null 且非数组的对象。按 `kind` 区分四类步骤。

1. `{ kind: "percentOff", bps }`
   - `bps` 必须是安全整数，且 `0 <= bps <= 10000`
   - `off = halfUp(current * bps / 10000)`
   - 下一步当前金额为 `current - off`
2. `{ kind: "amountOff", cents }`
   - `cents` 必须是安全整数，且 `cents >= 0`
   - `off = min(cents, current)`
   - 下一步当前金额为 `current - off`，结果不会小于 0
3. `{ kind: "percentFee", bps }`
   - `bps` 必须是安全整数，且 `0 <= bps <= 10000`
   - `fee = halfUp(current * bps / 10000)`
   - 下一步当前金额为 `current + fee`
   - 若相加后不是安全整数，必须抛出异常
4. `{ kind: "cap", cents }`
   - `cents` 必须是安全整数，且 `cents >= 0`
   - 下一步当前金额为 `min(current, cents)`

`kind` 为其他值、缺少对应字段、或字段不满足上述约束时，必须抛出异常。对象上的其他字段一律忽略。异常类型与消息不作要求。

## 对半入

`current` 与 `bps` 均为非负安全整数。

- 令 `n = current * bps`，`d = 10000`
- `halfUp(n / d)` 定义为，若 `(n mod d) * 2 >= d`，则取 `floor(n / d) + 1`，否则取 `floor(n / d)`
- 等价写法，`floor((n + 5000) / 10000)`，但必须使用精确整数运算

`current * bps` 可能超出安全整数范围，必须先按精确整数计算。禁止使用 IEEE 浮点乘法、除法或 `Math.round`。

空 `steps` 时，应付金额等于 `subtotal`。

## 返回值

返回一个只含以下字段的新对象。

- `subtotal` 为订单行合计整数分
- `payable` 为全部步骤执行完后的当前金额
- `trail` 为整数数组，长度等于 `steps.length`，第 `k` 项是执行完第 `k` 步之后的当前金额

不得修改 `lines`、`steps` 以及它们的元素。`trail` 必须是新数组。

## 公开演算例

### 例 1

`lines = [{ sku: "A", qty: 1, unitCents: 199 }]`，`steps = [{ kind: "percentOff", bps: 1000 }, { kind: "percentFee", bps: 500 }]`。

- `subtotal = 199`
- `percentOff` 为`halfUp(199 * 1000 / 10000) = halfUp(19.9) = 20`，当前金额 `179`
- `percentFee` 为`halfUp(179 * 500 / 10000) = halfUp(8.95) = 9`，当前金额 `188`
- 返回 `{ subtotal: 199, payable: 188, trail: [179, 188] }`

### 例 2

`lines = [{ sku: "A", qty: 1, unitCents: 100 }]`，`steps = [{ kind: "percentOff", bps: 3333 }, { kind: "amountOff", cents: 10 }, { kind: "cap", cents: 50 }]`。

- `percentOff` 为`halfUp(100 * 3333 / 10000) = halfUp(33.33) = 33`，当前金额 `67`
- `amountOff` 为当前金额 `57`
- `cap` 为当前金额 `50`
- 返回 `{ subtotal: 100, payable: 50, trail: [67, 57, 50] }`
