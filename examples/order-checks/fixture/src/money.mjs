// The order fixture intentionally contains a price parsing defect.
export function parsePrice(value) {
  return Math.round(parseFloat(value));
}
