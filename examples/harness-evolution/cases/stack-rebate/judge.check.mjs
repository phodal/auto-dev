import assert from "node:assert/strict";
import { test } from "node:test";
import { quoteStack } from "./src/solution.mjs";

function clone(value) {
  return JSON.parse(JSON.stringify(value));
}

function halfUpBps(current, bps) {
  const n = BigInt(current) * BigInt(bps);
  const q = n / 10000n;
  const r = n % 10000n;
  return Number(r * 2n >= 10000n ? q + 1n : q);
}

function oracleQuote(lines, steps) {
  const subtotal = lines.reduce((sum, line) => sum + line.qty * line.unitCents, 0);
  let current = subtotal;
  const trail = [];
  for (const step of steps) {
    if (step.kind === "percentOff") {
      current -= halfUpBps(current, step.bps);
    } else if (step.kind === "amountOff") {
      current -= Math.min(step.cents, current);
    } else if (step.kind === "percentFee") {
      current += halfUpBps(current, step.bps);
    } else if (step.kind === "cap") {
      current = Math.min(current, step.cents);
    }
    trail.push(current);
  }
  return { subtotal, payable: current, trail };
}

function rng(seed) {
  let state = seed >>> 0;
  return () => {
    state = (Math.imul(state ^ (state >>> 15), 2246822519) + 3266489917) >>> 0;
    return state / 4294967296;
  };
}

test("public half-up example applies percent off before percent fee", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 199 }];
  const steps = [
    { kind: "percentOff", bps: 1000 },
    { kind: "percentFee", bps: 500 },
  ];
  assert.deepEqual(quoteStack(lines, steps), {
    subtotal: 199,
    payable: 188,
    trail: [179, 188],
  });
});

test("public mixed steps apply cap after amount off", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 100 }];
  const steps = [
    { kind: "percentOff", bps: 3333 },
    { kind: "amountOff", cents: 10 },
    { kind: "cap", cents: 50 },
  ];
  assert.deepEqual(quoteStack(lines, steps), {
    subtotal: 100,
    payable: 50,
    trail: [67, 57, 50],
  });
});

test("empty steps leave payable equal to subtotal", () => {
  const lines = [
    { sku: "A", qty: 2, unitCents: 15 },
    { sku: "B", qty: 1, unitCents: 7 },
  ];
  assert.deepEqual(quoteStack(lines, []), {
    subtotal: 37,
    payable: 37,
    trail: [],
  });
});

test("exact half rounds away from zero", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 1 }];
  assert.deepEqual(quoteStack(lines, [{ kind: "percentOff", bps: 5000 }]), {
    subtotal: 1,
    payable: 0,
    trail: [0],
  });
  assert.deepEqual(quoteStack(lines, [{ kind: "percentFee", bps: 5000 }]), {
    subtotal: 1,
    payable: 2,
    trail: [2],
  });
});

test("amount off cannot drive the running total below zero", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 8 }];
  assert.deepEqual(quoteStack(lines, [{ kind: "amountOff", cents: 20 }, { kind: "percentFee", bps: 1000 }]), {
    subtotal: 8,
    payable: 0,
    trail: [0, 0],
  });
});

test("step order changes the payable amount", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 100 }];
  const feeThenOff = quoteStack(lines, [
    { kind: "percentFee", bps: 1000 },
    { kind: "percentOff", bps: 1000 },
  ]);
  const offThenFee = quoteStack(lines, [
    { kind: "percentOff", bps: 1000 },
    { kind: "percentFee", bps: 1000 },
  ]);
  assert.deepEqual(feeThenOff, { subtotal: 100, payable: 99, trail: [110, 99] });
  assert.deepEqual(offThenFee, { subtotal: 100, payable: 99, trail: [90, 99] });
});

test("cap is applied at its own position rather than at the end", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 80 }];
  assert.deepEqual(quoteStack(lines, [
    { kind: "cap", cents: 50 },
    { kind: "percentFee", bps: 1000 },
  ]), {
    subtotal: 80,
    payable: 55,
    trail: [50, 55],
  });
});

test("invalid lines and steps are rejected", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 10 }];
  assert.throws(() => quoteStack([], []));
  assert.throws(() => quoteStack(lines, null));
  assert.throws(() => quoteStack(lines, [{ kind: "percentOff", bps: 10001 }]));
  assert.throws(() => quoteStack(lines, [{ kind: "amountOff", cents: -1 }]));
  assert.throws(() => quoteStack(lines, [{ kind: "unknown", bps: 1 }]));
  assert.throws(() => quoteStack([{ sku: "A", qty: 1.2, unitCents: 3 }], []));
});

test("fee overflow past the safe integer range is rejected", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: Number.MAX_SAFE_INTEGER }];
  assert.throws(() => quoteStack(lines, [{ kind: "percentFee", bps: 1 }]));
});

test("caller inputs stay unchanged", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: 40, tag: "x" }];
  const steps = [{ kind: "percentOff", bps: 2500, note: "keep" }];
  const lineSnap = clone(lines);
  const stepSnap = clone(steps);
  const result = quoteStack(lines, steps);
  assert.deepEqual(lines, lineSnap);
  assert.deepEqual(steps, stepSnap);
  assert.deepEqual(result, oracleQuote(lineSnap, stepSnap));
});

test("seeded random stacks match an independent half-up oracle", () => {
  const next = rng(20270104);
  const kinds = ["percentOff", "amountOff", "percentFee", "cap"];
  for (let n = 0; n < 200; n += 1) {
    const lineCount = 1 + Math.floor(next() * 4);
    const lines = [];
    for (let i = 0; i < lineCount; i += 1) {
      lines.push({
        sku: `S${i}`,
        qty: 1 + Math.floor(next() * 4),
        unitCents: Math.floor(next() * 90),
      });
    }
    const stepCount = Math.floor(next() * 5);
    const steps = [];
    for (let i = 0; i < stepCount; i += 1) {
      const kind = kinds[Math.floor(next() * kinds.length)];
      if (kind === "percentOff" || kind === "percentFee") {
        steps.push({ kind, bps: Math.floor(next() * 10001) });
      } else {
        steps.push({ kind, cents: Math.floor(next() * 120) });
      }
    }
    assert.deepEqual(quoteStack(lines, steps), oracleQuote(lines, steps));
  }
});

test("extreme safe-integer stacks match the independent oracle", () => {
  const lines = [{ sku: "A", qty: 1, unitCents: Number.MAX_SAFE_INTEGER }];
  const cases = [
    [],
    [{ kind: "percentOff", bps: 1 }],
    [{ kind: "percentOff", bps: 5000 }, { kind: "amountOff", cents: 9 }],
    [{ kind: "cap", cents: 123456 }, { kind: "percentFee", bps: 2500 }],
    [{ kind: "percentOff", bps: 10000 }, { kind: "percentFee", bps: 10000 }],
  ];
  for (const steps of cases) {
    assert.deepEqual(quoteStack(lines, steps), oracleQuote(lines, steps));
  }
});
