# 组合折扣后的行金额分摊

本文件是本地模拟工程夹具的业务规格，不对应任何真实支付、税务或货币规则。实现必须完整遵守本文，不得用未写出的惯例补全规则。

## 导出

保留 `src/solution.mjs` 的导出签名。

```js
export function allocateBundle(lines, discountBps)
```

## 输入

`lines` 必须是数组，且至少包含 1 个元素。每个元素必须是非 null 且非数组的对象。各字段的要求如下。

- `sku` 为字符串，且 `sku.length >= 1`。空白字符串合法，不做修剪。
- `qty` 为安全整数，且 `qty >= 1`。
- `unitCents` 为安全整数，且 `unitCents >= 0`。
- 对象上的其他字段一律忽略。

`discountBps` 必须是安全整数，且满足 `0 <= discountBps <= 10000`。没有默认值。

任一条件不满足时必须抛出异常。异常类型与消息不作要求。

## 行金额与合计

行号 `i` 从 0 开始。

- `amount_i = qty_i * unitCents_i`
- 若 `amount_i` 不是安全整数，必须抛出异常。

`subtotal` 为所有 `amount_i` 之和。若该和不是安全整数，必须抛出异常。

## 折扣与应付

金额使用精确整数运算。

- `discount = floor(subtotal * discountBps / 10000)`
- `payable = subtotal - discount`

`subtotal * discountBps` 可能超出安全整数范围，必须先按精确整数计算再取整。`discount` 与 `payable` 本身一定是安全整数。

禁止使用 IEEE 浮点乘法或除法计算上述结果。

## 分摊

返回的 `shares` 与 `lines` 等长、同序。

若 `subtotal === 0`，每一行的份额都是 `0`。此时 `payable` 也是 `0`。

当 `subtotal > 0` 时按以下步骤计算。

1. 先计算基础份额与分数余数。
   - `base_i = floor(payable * amount_i / subtotal)`
   - `frac_i = (payable * amount_i) mod subtotal`
2. `leftover = payable - sum(base_i)`。`leftover` 满足 `0 <= leftover < lines.length`。
3. 将 `leftover` 个 1 分，按下列顺序每次分给一行。
   - 优先选择 `frac_i` 更大的行。
   - `frac_i` 相同则选择下标更小的行。
4. 金额为 0 的行 `base_i = 0` 且 `frac_i = 0`，仍参与上述余数排序。

最终结果须满足两个条件。

- 每个 `shares[i]` 都是大于等于 0 的安全整数。
- `sum(shares) === payable`。

`payable * amount_i` 可能超出安全整数范围，必须按精确整数计算 `base_i` 与 `frac_i`。

## 返回值

返回一个只含以下字段的新对象。

- `subtotal` 为整数
- `discount` 为整数
- `payable` 为整数
- `shares` 为整数数组

不得修改 `lines` 数组本身，也不得修改其中任何行对象。`shares` 必须是新数组。

## 公开演算例

### 例 1

`lines = [{ sku: "A", qty: 1, unitCents: 100 }, { sku: "B", qty: 2, unitCents: 100 }]`，`discountBps = 1000`。

- `amount = [100, 200]`，`subtotal = 300`
- `discount = floor(300 * 1000 / 10000) = 30`，`payable = 270`
- `base = [floor(270 * 100 / 300), floor(270 * 200 / 300)] = [90, 180]`
- `leftover = 0`
- 返回 `{ subtotal: 300, discount: 30, payable: 270, shares: [90, 180] }`

### 例 2

`lines = [{ sku: "A", qty: 1, unitCents: 1 }, { sku: "B", qty: 1, unitCents: 1 }, { sku: "C", qty: 1, unitCents: 2 }]`，`discountBps = 2500`。

- `amount = [1, 1, 2]`，`subtotal = 4`
- `discount = floor(4 * 2500 / 10000) = 1`，`payable = 3`
- `base = [0, 0, 1]`，`frac = [3, 3, 2]`，`leftover = 2`
- 分数余数最大的两行是下标 0 与 1
- 返回 `{ subtotal: 4, discount: 1, payable: 3, shares: [1, 1, 1] }`
