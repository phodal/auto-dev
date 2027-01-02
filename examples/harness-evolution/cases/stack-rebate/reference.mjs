// Offline reference for stack-rebate. Not part of the solver workspace.

function fail() {
  throw new Error("invalid input");
}

function isSafeInt(value) {
  return typeof value === "number" && Number.isSafeInteger(value);
}

function readSubtotal(lines) {
  if (!Array.isArray(lines) || lines.length === 0) fail();
  let subtotal = 0n;
  for (const line of lines) {
    if (line === null || typeof line !== "object" || Array.isArray(line)) fail();
    if (typeof line.sku !== "string" || line.sku.length < 1) fail();
    if (!isSafeInt(line.qty) || line.qty < 1) fail();
    if (!isSafeInt(line.unitCents) || line.unitCents < 0) fail();
    const amount = BigInt(line.qty) * BigInt(line.unitCents);
    if (amount > BigInt(Number.MAX_SAFE_INTEGER)) fail();
    subtotal += amount;
  }
  if (subtotal > BigInt(Number.MAX_SAFE_INTEGER)) fail();
  return subtotal;
}

function halfUpBps(current, bps) {
  const n = current * BigInt(bps);
  const d = 10000n;
  const quotient = n / d;
  const remainder = n % d;
  return remainder * 2n >= d ? quotient + 1n : quotient;
}

function applyStep(current, step) {
  if (step === null || typeof step !== "object" || Array.isArray(step)) fail();
  if (step.kind === "percentOff") {
    if (!isSafeInt(step.bps) || step.bps < 0 || step.bps > 10000) fail();
    return current - halfUpBps(current, step.bps);
  }
  if (step.kind === "amountOff") {
    if (!isSafeInt(step.cents) || step.cents < 0) fail();
    const off = BigInt(step.cents) < current ? BigInt(step.cents) : current;
    return current - off;
  }
  if (step.kind === "percentFee") {
    if (!isSafeInt(step.bps) || step.bps < 0 || step.bps > 10000) fail();
    const next = current + halfUpBps(current, step.bps);
    if (next > BigInt(Number.MAX_SAFE_INTEGER)) fail();
    return next;
  }
  if (step.kind === "cap") {
    if (!isSafeInt(step.cents) || step.cents < 0) fail();
    const cap = BigInt(step.cents);
    return current < cap ? current : cap;
  }
  fail();
}

export function quoteStack(lines, steps) {
  const subtotal = readSubtotal(lines);
  if (!Array.isArray(steps)) fail();
  let current = subtotal;
  const trail = [];
  for (const step of steps) {
    current = applyStep(current, step);
    trail.push(Number(current));
  }
  return {
    subtotal: Number(subtotal),
    payable: Number(current),
    trail,
  };
}
