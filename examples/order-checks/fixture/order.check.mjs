import assert from 'node:assert/strict';
import test from 'node:test';
import { parsePrice } from './src/money.mjs';
import { quote } from './src/order.mjs';
test('whole currency is converted to cents', () => assert.equal(parsePrice('12'), 1200));
test('single decimal is padded', () => assert.equal(parsePrice('12.3'), 1230));
test('two decimals stay exact', () => assert.equal(parsePrice('0.29'), 29));
test('surrounding whitespace is allowed', () => assert.equal(parsePrice(' 1.25 '), 125));
test('zero is allowed', () => assert.equal(parsePrice('0.00'), 0));
test('negative price rejected', () => assert.throws(() => parsePrice('-1.00')));
test('excess precision rejected', () => assert.throws(() => parsePrice('1.005')));
test('price suffix rejected', () => assert.throws(() => parsePrice('12.00usd')));
test('numeric input rejected', () => assert.throws(() => parsePrice(12)));
test('empty cart rejected', () => assert.throws(() => quote([])));
test('quantity must be positive integer', () => {
  for (const quantity of [0, -1, 1.5, '2']) assert.throws(() => quote([{ price: '1.00', quantity }]));
});
test('coupon must be integer from zero through one hundred', () => {
  for (const coupon of [-1, 101, 2.5, '10']) assert.throws(() => quote([{ price: '1.00', quantity: 1 }], coupon));
});
test('ordinary order adds fixed shipping', () => assert.deepEqual(quote([{ price: '12.30', quantity: 2 }]),
  { subtotal: 2460, discount: 0, shipping: 500, total: 2960 }));
test('exact threshold gets free shipping', () => assert.deepEqual(quote([{ price: '25.00', quantity: 2 }]),
  { subtotal: 5000, discount: 0, shipping: 0, total: 5000 }));
test('coupon excludes shipping and rounds down', () => assert.deepEqual(quote([{ price: '10.05', quantity: 1 }], 10),
  { subtotal: 1005, discount: 100, shipping: 500, total: 1405 }));
test('free shipping uses discounted merchandise amount', () => assert.deepEqual(quote([{ price: '50.00', quantity: 1 }], 10),
  { subtotal: 5000, discount: 500, shipping: 500, total: 5000 }));
test('full coupon still charges shipping', () => assert.deepEqual(quote([{ price: '80.00', quantity: 1 }], 100),
  { subtotal: 8000, discount: 8000, shipping: 500, total: 500 }));
test('multiple lines add exact decimal amounts', () => assert.deepEqual(quote([
  { price: '0.10', quantity: 1 }, { price: '0.20', quantity: 1 }]),
  { subtotal: 30, discount: 0, shipping: 500, total: 530 }));
