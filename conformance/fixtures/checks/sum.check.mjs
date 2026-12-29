import assert from "node:assert/strict";
import test from "node:test";
import { sum } from "./sum.mjs";

test("adds positive integers", () => assert.equal(sum(2, 3), 5));
test("supports negative operands", () => assert.equal(sum(4, -2), 2));
