import assert from "node:assert/strict";
import { test } from "node:test";
import { settleReturn } from "./src/solution.mjs";

function clone(value) {
  return JSON.parse(JSON.stringify(value));
}

function oracleSettle(lines, discountBps, returns) {
  const amounts = lines.map((line) => line.qty * line.unitCents);
  const subtotal = amounts.reduce((sum, amount) => sum + amount, 0);
  const discount = Number((BigInt(subtotal) * BigInt(discountBps)) / 10000n);
  const payable = subtotal - discount;
  const shares = amounts.map(() => 0);
  if (subtotal > 0) {
    let assigned = 0;
    let lastPositive = -1;
    for (let i = 0; i < amounts.length; i += 1) {
      shares[i] = Number((BigInt(payable) * BigInt(amounts[i])) / BigInt(subtotal));
      assigned += shares[i];
      if (amounts[i] > 0) lastPositive = i;
    }
    shares[lastPositive] += payable - assigned;
  }
  const ret = lines.map(() => 0);
  for (const item of returns) ret[item.index] = item.qty;
  const lineRefunds = lines.map((line, i) => {
    if (ret[i] === 0) return 0;
    if (ret[i] === line.qty) return shares[i];
    return Number((BigInt(shares[i]) * BigInt(ret[i])) / BigInt(line.qty));
  });
  const refund = lineRefunds.reduce((sum, value) => sum + value, 0);
  return { payable, refund, remaining: payable - refund, lineRefunds };
}

function rng(seed) {
  let state = seed >>> 0;
  return () => {
    state ^= state << 13;
    state ^= state >>> 17;
    state ^= state << 5;
    return (state >>> 0) / 4294967296;
  };
}

test("public remainder example refunds the last positive line in full", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 10 },
    { sku: "B", qty: 1, unitCents: 10 },
    { sku: "C", qty: 1, unitCents: 11 },
  ];
  assert.deepEqual(settleReturn(lines, 500, [{ index: 2, qty: 1 }]), {
    payable: 30,
    refund: 12,
    remaining: 18,
    lineRefunds: [0, 0, 12],
  });
});

test("public partial quantity example floors the refund", () => {
  const lines = [{ sku: "A", qty: 3, unitCents: 10 }];
  assert.deepEqual(settleReturn(lines, 0, [{ index: 0, qty: 1 }]), {
    payable: 30,
    refund: 10,
    remaining: 20,
    lineRefunds: [10],
  });
});

test("partial return keeps leftover cents with unreturned units", () => {
  const lines = [{ sku: "A", qty: 3, unitCents: 5 }];
  assert.deepEqual(settleReturn(lines, 1000, [{ index: 0, qty: 2 }]), {
    payable: 14,
    refund: 9,
    remaining: 5,
    lineRefunds: [9],
  });
});

test("empty returns refund nothing", () => {
  const lines = [
    { sku: "A", qty: 2, unitCents: 11 },
    { sku: "B", qty: 1, unitCents: 8 },
  ];
  assert.deepEqual(settleReturn(lines, 0, []), {
    payable: 30,
    refund: 0,
    remaining: 30,
    lineRefunds: [0, 0],
  });
});

test("discount floor is applied before last-positive remainder placement", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 5 },
    { sku: "B", qty: 1, unitCents: 5 },
    { sku: "C", qty: 1, unitCents: 5 },
  ];
  assert.deepEqual(settleReturn(lines, 1000, [{ index: 0, qty: 1 }, { index: 2, qty: 1 }]), {
    payable: 14,
    refund: 10,
    remaining: 4,
    lineRefunds: [4, 0, 6],
  });
});

test("zero-amount trailing lines cannot receive leftover cents", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: 10 },
    { sku: "B", qty: 1, unitCents: 11 },
    { sku: "Z", qty: 4, unitCents: 0 },
  ];
  assert.deepEqual(settleReturn(lines, 500, [{ index: 1, qty: 1 }]), {
    payable: 20,
    refund: 11,
    remaining: 9,
    lineRefunds: [0, 11, 0],
  });
});

test("invalid returns and duplicate indexes are rejected", () => {
  const lines = [{ sku: "A", qty: 2, unitCents: 9 }, { sku: "B", qty: 1, unitCents: 4 }];
  assert.throws(() => settleReturn(lines, 0, null));
  assert.throws(() => settleReturn(lines, 0, [{ index: 2, qty: 1 }]));
  assert.throws(() => settleReturn(lines, 0, [{ index: 0, qty: 3 }]));
  assert.throws(() => settleReturn(lines, 0, [{ index: 0, qty: 1 }, { index: 0, qty: 1 }]));
  assert.throws(() => settleReturn([], 0, []));
  assert.throws(() => settleReturn(lines, 10001, []));
});

test("unsafe products are rejected", () => {
  assert.throws(() => settleReturn([{ sku: "A", qty: 3, unitCents: Number.MAX_SAFE_INTEGER }], 0, []));
});

test("caller inputs stay unchanged", () => {
  const lines = [
    { sku: "A", qty: 2, unitCents: 13 },
    { sku: "B", qty: 1, unitCents: 7 },
  ];
  const returns = [{ index: 0, qty: 1 }];
  const lineSnap = clone(lines);
  const returnSnap = clone(returns);
  const result = settleReturn(lines, 750, returns);
  assert.deepEqual(lines, lineSnap);
  assert.deepEqual(returns, returnSnap);
  assert.equal(result.refund + result.remaining, result.payable);
});

test("full line return refunds remainder cents that landed on that line", () => {
  const lines = [
    { sku: "A", qty: 2, unitCents: 7 },
    { sku: "B", qty: 2, unitCents: 7 },
  ];
  const full = settleReturn(lines, 1500, [{ index: 1, qty: 2 }]);
  const partial = settleReturn(lines, 1500, [{ index: 1, qty: 1 }]);
  assert.equal(full.lineRefunds[1] > partial.lineRefunds[1] * 2 || full.lineRefunds[1] === partial.lineRefunds[1] * 2, true);
  assert.deepEqual(full, oracleSettle(lines, 1500, [{ index: 1, qty: 2 }]));
  assert.deepEqual(partial, oracleSettle(lines, 1500, [{ index: 1, qty: 1 }]));
});

test("seeded random returns match an independent last-positive oracle", () => {
  const next = rng(20270103);
  for (let n = 0; n < 220; n += 1) {
    const count = 1 + Math.floor(next() * 5);
    const lines = [];
    for (let i = 0; i < count; i += 1) {
      lines.push({
        sku: `S${i}`,
        qty: 1 + Math.floor(next() * 4),
        unitCents: Math.floor(next() * 60),
      });
    }
    const discountBps = Math.floor(next() * 10001);
    const returns = [];
    for (let i = 0; i < count; i += 1) {
      if (next() < 0.55) {
        returns.push({ index: i, qty: 1 + Math.floor(next() * lines[i].qty) });
      }
    }
    assert.deepEqual(settleReturn(lines, discountBps, returns), oracleSettle(lines, discountBps, returns));
  }
});

test("extreme safe-integer returns match the independent oracle", () => {
  const lines = [
    { sku: "A", qty: 1, unitCents: Number.MAX_SAFE_INTEGER - 21 },
    { sku: "B", qty: 2, unitCents: 5 },
    { sku: "C", qty: 1, unitCents: 0 },
  ];
  const cases = [
    [0, []],
    [1, [{ index: 0, qty: 1 }]],
    [2500, [{ index: 1, qty: 1 }]],
    [10000, [{ index: 1, qty: 2 }]],
  ];
  for (const [discountBps, returns] of cases) {
    assert.deepEqual(settleReturn(lines, discountBps, returns), oracleSettle(lines, discountBps, returns));
  }
});
