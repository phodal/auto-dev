// Offline reference for return-settle. Not part of the solver workspace.

function fail() {
  throw new Error("invalid input");
}

function isSafeInt(value) {
  return typeof value === "number" && Number.isSafeInteger(value);
}

function readOrder(lines, discountBps) {
  if (!Array.isArray(lines) || lines.length === 0) fail();
  if (!isSafeInt(discountBps) || discountBps < 0 || discountBps > 10000) fail();
  const qty = [];
  const amounts = [];
  let subtotal = 0n;
  for (const line of lines) {
    if (line === null || typeof line !== "object" || Array.isArray(line)) fail();
    if (typeof line.sku !== "string" || line.sku.length < 1) fail();
    if (!isSafeInt(line.qty) || line.qty < 1) fail();
    if (!isSafeInt(line.unitCents) || line.unitCents < 0) fail();
    const amount = BigInt(line.qty) * BigInt(line.unitCents);
    if (amount > BigInt(Number.MAX_SAFE_INTEGER)) fail();
    qty.push(line.qty);
    amounts.push(amount);
    subtotal += amount;
  }
  if (subtotal > BigInt(Number.MAX_SAFE_INTEGER)) fail();
  const discount = (subtotal * BigInt(discountBps)) / 10000n;
  return { qty, amounts, subtotal, payable: subtotal - discount };
}

function allocateToLastPositive(payable, amounts, subtotal) {
  const shares = amounts.map(() => 0n);
  if (subtotal === 0n) return shares;
  let assigned = 0n;
  let lastPositive = -1;
  for (let i = 0; i < amounts.length; i += 1) {
    const base = (payable * amounts[i]) / subtotal;
    shares[i] = base;
    assigned += base;
    if (amounts[i] > 0n) lastPositive = i;
  }
  shares[lastPositive] += payable - assigned;
  return shares;
}

function readReturns(returns, lineCount, qty) {
  if (!Array.isArray(returns)) fail();
  const ret = Array.from({ length: lineCount }, () => 0);
  const seen = new Set();
  for (const item of returns) {
    if (item === null || typeof item !== "object" || Array.isArray(item)) fail();
    if (!isSafeInt(item.index) || item.index < 0 || item.index >= lineCount) fail();
    if (seen.has(item.index)) fail();
    if (!isSafeInt(item.qty) || item.qty < 1 || item.qty > qty[item.index]) fail();
    seen.add(item.index);
    ret[item.index] = item.qty;
  }
  return ret;
}

export function settleReturn(lines, discountBps, returns) {
  const order = readOrder(lines, discountBps);
  const shares = allocateToLastPositive(order.payable, order.amounts, order.subtotal);
  const ret = readReturns(returns, lines.length, order.qty);
  const lineRefunds = [];
  let refund = 0n;
  for (let i = 0; i < lines.length; i += 1) {
    let value = 0n;
    if (ret[i] === 0) {
      value = 0n;
    } else if (ret[i] === order.qty[i]) {
      value = shares[i];
    } else {
      value = (shares[i] * BigInt(ret[i])) / BigInt(order.qty[i]);
    }
    lineRefunds.push(Number(value));
    refund += value;
  }
  return {
    payable: Number(order.payable),
    refund: Number(refund),
    remaining: Number(order.payable - refund),
    lineRefunds,
  };
}
