import assert from "node:assert/strict";
import { test } from "node:test";
import { allocateBundle } from "./src/solution.mjs";

function clone(value) {
  return JSON.parse(JSON.stringify(value));
}

function oracleAllocate(lines, discountBps) {
  const amounts = lines.map((line) => line.qty * line.unitCents);
  const subtotal = amounts.reduce((sum, amount) => sum + amount, 0);
  const discount = Number((BigInt(subtotal) * BigInt(discountBps)) / 10000n);
  const payable = subtotal - discount;
  const shares = amounts.map(() => 0);
  if (subtotal === 0) {
    return { subtotal, discount, payable, shares };
  }
  const frac = [];
  let assigned = 0;
  for (let i = 0; i < amounts.length; i += 1) {
    const product = BigInt(payable) * BigInt(amounts[i]);
    shares[i] = Number(product / BigInt(subtotal));
    frac[i] = product % BigInt(subtotal);
    assigned += shares[i];
  }
  const leftover = payable - assigned;
  const order = amounts.map((_, i) => i);
  order.sort((a, b) => {
    if (frac[a] === frac[b]) return a - b;
    return frac[a] > frac[b] ? -1 : 1;
  });
  for (let k = 0; k < leftover; k += 1) {
    shares[order[k]] += 1;
  }
  return { subtotal, discount, payable, shares };
}

function rng(seed) {
  let state = seed >>> 0;
  return () => {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return state / 4294967296;
  };
}

test("public example splits a ten percent bundle discount", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 100 },
    { sku: "B", qty: 2, unitCents: 100 },
  ];
  assert.deepEqual(allocateBundle(lines, 1000), {
    subtotal: 300,
    discount: 30,
    payable: 270,
    shares: [90, 180],
  });
});

test("public remainder example prefers larger fractional parts then lower index", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 1 },
    { sku: "B", qty: 1, unitCents: 1 },
    { sku: "C", qty: 1, unitCents: 2 },
  ];
  assert.deepEqual(allocateBundle(lines, 2500), {
    subtotal: 4,
    discount: 1,
    payable: 3,
    shares: [1, 1, 1],
  });
});

test("discount uses floor rather than nearest cent", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 15 }];
  assert.deepEqual(allocateBundle(lines, 1000), {
    subtotal: 15,
    discount: 1,
    payable: 14,
    shares: [14],
  });
});

test("tied fractional remainders award leftover cents to earlier lines", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 5 },
    { sku: "B", qty: 1, unitCents: 5 },
    { sku: "C", qty: 1, unitCents: 5 },
  ];
  assert.deepEqual(allocateBundle(lines, 1000), {
    subtotal: 15,
    discount: 1,
    payable: 14,
    shares: [5, 5, 4],
  });
});

test("zero unit prices keep a zero subtotal and zero shares", () => {
  const lines = [
    { sku: "Z1", qty: 3, unitCents: 0 },
    { sku: "Z2", qty: 1, unitCents: 0 },
  ];
  assert.deepEqual(allocateBundle(lines, 2500), {
    subtotal: 0,
    discount: 0,
    payable: 0,
    shares: [0, 0],
  });
});

test("full discount leaves every share at zero", () => {
  const lines = [
    { sku: "A", qty: 2, unitCents: 40 },
    { sku: "B", qty: 1, unitCents: 20 },
  ];
  assert.deepEqual(allocateBundle(lines, 10000), {
    subtotal: 100,
    discount: 100,
    payable: 0,
    shares: [0, 0],
  });
});

test("invalid containers and line fields are rejected", () => {
  const good = [{ sku: "A", qty: 1, unitCents: 10 }];
  for (const lines of [null, {}, [], [null], [{ sku: "", qty: 1, unitCents: 1 }], [{ sku: "A", qty: 0, unitCents: 1 }], [{ sku: "A", qty: 1.5, unitCents: 1 }], [{ sku: "A", qty: 1, unitCents: -1 }]]) {
    assert.throws(() => allocateBundle(lines, 0));
  }
  for (const discountBps of [-1, 10001, 1.5, "10", null, undefined]) {
    assert.throws(() => allocateBundle(good, discountBps));
  }
});

test("unsafe line products and subtotals are rejected", () => {
  assert.throws(() => allocateBundle([{ sku: "A", qty: 2, unitCents: Number.MAX_SAFE_INTEGER }], 0));
  assert.throws(() => allocateBundle([
    { sku: "A", qty: 1, unitCents: Number.MAX_SAFE_INTEGER },
    { sku: "B", qty: 1, unitCents: 1 },
  ], 0));
});

test("caller inputs stay unchanged", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 7, extra: true },
    { sku: "B", qty: 3, unitCents: 5 },
  ];
  const snapshot = clone(lines);
  const result = allocateBundle(lines, 1250);
  assert.deepEqual(lines, snapshot);
  assert.equal(result.shares.length, 2);
  assert.equal(result.shares.reduce((sum, share) => sum + share, 0), result.payable);
});

test("zero-amount lines stay at zero when leftover cents are exhausted", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 0 },
    { sku: "B", qty: 1, unitCents: 5 },
    { sku: "C", qty: 1, unitCents: 0 },
  ];
  assert.deepEqual(allocateBundle(lines, 0), {
    subtotal: 5,
    discount: 0,
    payable: 5,
    shares: [0, 5, 0],
  });
});

test("seeded random carts match an independent largest-remainder oracle", () => {
  const next = rng(20270102);
  for (let n = 0; n < 240; n += 1) {
    const count = 1 + Math.floor(next() * 6);
    const lines = [];
    for (let i = 0; i < count; i += 1) {
      lines.push({
        sku: `S${i}`,
        qty: 1 + Math.floor(next() * 5),
        unitCents: Math.floor(next() * 80),
      });
    }
    const discountBps = Math.floor(next() * 10001);
    assert.deepEqual(allocateBundle(lines, discountBps), oracleAllocate(lines, discountBps));
  }
});

test("extreme safe-integer carts match the independent oracle", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: Number.MAX_SAFE_INTEGER - 17 },
    { sku: "B", qty: 1, unitCents: 9 },
    { sku: "C", qty: 1, unitCents: 8 },
  ];
  for (const discountBps of [0, 1, 3333, 9999, 10000]) {
    assert.deepEqual(allocateBundle(lines, discountBps), oracleAllocate(lines, discountBps));
  }
});
