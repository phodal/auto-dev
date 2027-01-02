// Offline reference for bundle-share. Not part of the solver workspace.

function fail() {
  throw new Error("invalid input");
}

function isSafeInt(value) {
  return typeof value === "number" && Number.isSafeInteger(value);
}

function readLines(lines) {
  if (!Array.isArray(lines) || lines.length === 0) fail();
  const amounts = [];
  let subtotal = 0n;
  for (const line of lines) {
    if (line === null || typeof line !== "object" || Array.isArray(line)) fail();
    if (typeof line.sku !== "string" || line.sku.length < 1) fail();
    if (!isSafeInt(line.qty) || line.qty < 1) fail();
    if (!isSafeInt(line.unitCents) || line.unitCents < 0) fail();
    const amount = BigInt(line.qty) * BigInt(line.unitCents);
    if (amount > BigInt(Number.MAX_SAFE_INTEGER)) fail();
    amounts.push(amount);
    subtotal += amount;
  }
  if (subtotal > BigInt(Number.MAX_SAFE_INTEGER)) fail();
  return { amounts, subtotal };
}

function allocateLargestRemainder(payable, amounts, subtotal) {
  const shares = amounts.map(() => 0);
  if (subtotal === 0n) return shares;
  const ranked = [];
  let assigned = 0n;
  for (let i = 0; i < amounts.length; i += 1) {
    const product = payable * amounts[i];
    const base = product / subtotal;
    const frac = product % subtotal;
    shares[i] = Number(base);
    assigned += base;
    ranked.push({ i, frac });
  }
  ranked.sort((left, right) => {
    if (left.frac === right.frac) return left.i - right.i;
    return left.frac > right.frac ? -1 : 1;
  });
  let leftover = payable - assigned;
  for (let k = 0; leftover > 0n; k += 1) {
    shares[ranked[k].i] += 1;
    leftover -= 1n;
  }
  return shares;
}

export function allocateBundle(lines, discountBps) {
  if (!isSafeInt(discountBps) || discountBps < 0 || discountBps > 10000) fail();
  const { amounts, subtotal } = readLines(lines);
  const discount = (subtotal * BigInt(discountBps)) / 10000n;
  const payable = subtotal - discount;
  return {
    subtotal: Number(subtotal),
    discount: Number(discount),
    payable: Number(payable),
    shares: allocateLargestRemainder(payable, amounts, subtotal),
  };
}
