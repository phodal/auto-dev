# 部分退货结算

本文件是本地模拟工程夹具的业务规格，不对应任何真实支付、税务或货币规则。实现必须完整遵守本文，不得用未写出的惯例补全规则。原订单的余数归属规则只适用于本题，不能改用其他分摊惯例。

## 导出

保留 `src/solution.mjs` 的导出签名。

```js
export function settleReturn(lines, discountBps, returns)
```

## 原订单输入

`lines` 必须是数组，且至少包含 1 个元素。每个元素必须是非 null 且非数组的对象。各字段的要求如下。

- `sku` 为字符串，且 `sku.length >= 1`。空白字符串合法，不做修剪。
- `qty` 为安全整数，且 `qty >= 1`。
- `unitCents` 为安全整数，且 `unitCents >= 0`。
- 对象上的其他字段一律忽略。

`discountBps` 必须是安全整数，且满足 `0 <= discountBps <= 10000`。没有默认值。

## 退货输入

`returns` 必须是数组，允许为空数组。每个元素必须是非 null 且非数组的对象。各字段的要求如下。

- `index` 为安全整数，且 `0 <= index < lines.length`
- `qty` 为安全整数，且 `1 <= qty <= lines[index].qty`
- 对象上的其他字段一律忽略。

同一个 `index` 在 `returns` 中最多出现一次。`returns` 的排列顺序不影响结果。

任一输入条件不满足时必须抛出异常。异常类型与消息不作要求。

## 原订单金额

行号 `i` 从 0 开始。

- `amount_i = qty_i * unitCents_i`
- 若 `amount_i` 不是安全整数，必须抛出异常。

`subtotal` 为所有 `amount_i` 之和。若该和不是安全整数，必须抛出异常。

金额使用精确整数运算。

- `discount = floor(subtotal * discountBps / 10000)`
- `payable = subtotal - discount`

`subtotal * discountBps` 可能超出安全整数范围，必须先按精确整数计算再取整。禁止使用 IEEE 浮点乘法或除法。

## 原订单行分摊

记原分摊为 `share_i`。

若 `subtotal === 0`，每一行 `share_i = 0`。

当 `subtotal > 0` 时按以下步骤计算。

1. `base_i = floor(payable * amount_i / subtotal)`
2. `leftover = payable - sum(base_i)`
3. 若 `leftover > 0`，把全部 `leftover` 分加到**最后一条** `amount_i > 0` 的行上。
4. `amount_i === 0` 的行份额恒为 0，不能接收余数。

`payable * amount_i` 可能超出安全整数范围，必须按精确整数计算。

## 退款

`lineRefunds` 与 `lines` 等长、同序。记第 `i` 行退货数量为 `ret_i`，若 `returns` 中存在该下标则为对应 `qty`，否则为 `0`。

- 若 `ret_i === 0`，`lineRefunds[i] = 0`
- 若 `ret_i === qty_i`，`lineRefunds[i] = share_i`。整行退完时，该行原分摊中的全部余数分一并退回。
- 否则，`lineRefunds[i] = floor(share_i * ret_i / qty_i)`。未退完的件数继续保留该行尚未退回的分。

最后结算退款与余额。

- `refund = sum(lineRefunds)`
- `remaining = payable - refund`

必须满足 `refund + remaining === payable`，且各字段都是安全整数。

## 返回值

返回一个只含以下字段的新对象。

- `payable` 为原订单应付整数分
- `refund` 为本次退款合计整数分
- `remaining` 为退后仍应付整数分
- `lineRefunds` 为整数数组

不得修改 `lines`、`returns` 以及它们的元素。`lineRefunds` 必须是新数组。

## 公开演算例

### 例 1

`lines = [{ sku: "A", qty: 1, unitCents: 10 }, { sku: "B", qty: 1, unitCents: 10 }, { sku: "C", qty: 1, unitCents: 11 }]`，`discountBps = 500`，`returns = [{ index: 2, qty: 1 }]`。

- `amount = [10, 10, 11]`，`subtotal = 31`
- `discount = floor(31 * 500 / 10000) = 1`，`payable = 30`
- `base = [floor(30 * 10 / 31), floor(30 * 10 / 31), floor(30 * 11 / 31)] = [9, 9, 10]`
- `leftover = 2`，最后一条正金额行是下标 2，故 `share = [9, 9, 12]`
- 整行退回下标 2，`lineRefunds = [0, 0, 12]`
- 返回 `{ payable: 30, refund: 12, remaining: 18, lineRefunds: [0, 0, 12] }`

### 例 2

`lines = [{ sku: "A", qty: 3, unitCents: 10 }]`，`discountBps = 0`，`returns = [{ index: 0, qty: 1 }]`。

- `payable = 30`，`share = [30]`
- 非整行退完，`lineRefunds = [floor(30 * 1 / 3)] = [10]`
- 返回 `{ payable: 30, refund: 10, remaining: 20, lineRefunds: [10] }`
