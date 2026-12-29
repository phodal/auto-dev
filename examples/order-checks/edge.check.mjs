import assert from 'node:assert/strict';
import test from 'node:test';
import { parsePrice } from './src/money.mjs';
import { quote } from './src/order.mjs';
const lines = price => [{ price, quantity: 1 }];

test('strict invalid price grammar', () => {
  for (const value of ['+1', '1e2', '0x10', '', ' ', '.5', '12.', null, {}, NaN]) {
    assert.throws(() => parsePrice(value));
  }
});
test('maximum safe price accepted exactly and next cent rejected', () => {
  assert.equal(parsePrice('90071992547409.91'), Number.MAX_SAFE_INTEGER);
  assert.throws(() => parsePrice('90071992547409.92'));
});
test('line multiplication overflow rejected', () => {
  assert.throws(() => quote([{ price: '90071992547409.91', quantity: 2 }]));
});
test('subtotal addition overflow rejected', () => {
  assert.throws(() => quote([...lines('90071992547409.91'), ...lines('0.01')]));
});
test('frozen inputs are preserved', () => {
  const input = Object.freeze([Object.freeze({ price: '9.99', quantity: 2 })]);
  assert.deepEqual(quote(input, 15), { subtotal: 1998, discount: 299, shipping: 500, total: 2199 });
  assert.deepEqual(input, [{ price: '9.99', quantity: 2 }]);
});
test('invalid containers and missing fields rejected', () => {
  for (const input of [null, {}, 'x', [null], [{}], [{ price: '1.00' }], [{ quantity: 2 }]]) {
    assert.throws(() => quote(input));
  }
});
test('non-finite coupons and quantities rejected', () => {
  for (const value of [NaN, Infinity, null, true, [], {}]) {
    assert.throws(() => quote(lines('1.00'), value));
    assert.throws(() => quote([{ price: '1.00', quantity: value }]));
  }
});
test('one cent half-discount rounds down', () => {
  assert.deepEqual(quote(lines('0.01'), 50), { subtotal: 1, discount: 0, shipping: 500, total: 501 });
});
test('shipping threshold immediately below and exactly at threshold', () => {
  assert.equal(quote(lines('49.99')).shipping, 500);
  assert.equal(quote(lines('50.00')).shipping, 0);
  assert.equal(quote(lines('100.00'), 50).shipping, 0);
  assert.equal(quote(lines('99.98'), 50).shipping, 500);
});
test('1010 generated orders agree with an independent BigInt calculation', () => {
  for (let coupon = 0; coupon <= 100; coupon++) {
    for (let index = 1; index <= 10; index++) {
      const cents = 127 * index + 1;
      const quantity = 1 + index;
      const price = `${Math.floor(cents / 100)}.${String(cents % 100).padStart(2, '0')}`;
      const subtotal = BigInt(cents) * BigInt(quantity);
      const discount = subtotal * BigInt(coupon) / 100n;
      const shipping = subtotal - discount >= 5000n ? 0n : 500n;
      assert.deepEqual(quote([{ price, quantity }], coupon), {
        subtotal: Number(subtotal), discount: Number(discount), shipping: Number(shipping),
        total: Number(subtotal - discount + shipping),
      });
    }
  }
});

test('safe integer discounts agree with exact arithmetic across 10100 cases', () => {
  for (let offset = 0n; offset < 100n; offset++) {
    const cents = BigInt(Number.MAX_SAFE_INTEGER) - offset;
    const price = `${cents / 100n}.${String(cents % 100n).padStart(2, '0')}`;
    for (let coupon = 0; coupon <= 100; coupon++) {
      const discount = cents * BigInt(coupon) / 100n;
      const shipping = cents - discount >= 5000n ? 0n : 500n;
      assert.deepEqual(quote([{ price, quantity: 1 }], coupon), {
        subtotal: Number(cents), discount: Number(discount), shipping: Number(shipping),
        total: Number(cents - discount + shipping),
      });
    }
  }
});
