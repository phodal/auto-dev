// TypeBox-shaped schemas keep Static<> when nested in arr/nullable/map.
import {
  arr, map, nullable, num, obj, opt, str, tuple, union,
  type Schema, type Static,
} from "../../schema/js/builders.mjs";

type Equal<A, B> = (<T>() => T extends A ? 1 : 2) extends (<T>() => T extends B ? 1 : 2) ? true : false;
type Expect<T extends true> = T;

const text = { "~kind": "String", type: "string" } as const;
const count = { "~kind": "Number", type: "number" } as const;
const flag = { "~kind": "Literal", const: "on" } as const;
const tagged = { "~unsafe": "low" as const };
const nested = { "~kind": "Array", items: text } as const;
const unknownKind = { "~kind": "Intersect", allOf: [text, count] } as const;
const widened = { "~kind": "String", type: "string" };
const plain = { type: "string" };

type _Direct = Expect<Equal<Static<typeof text>, string>>;

const texts = arr(text);
const maybe = nullable(text);
const table = map(text);
const counts = arr(count, { minItems: 1 });
const flags = nullable(flag);
const tags = map(tagged);
const grid = arr(nested);
const holes = arr(unknownKind);
const empty = arr(text, { default: [] });
const nil = nullable(text, { default: null });
const blankMap = map(count, { default: {} });
type _Empty = Expect<Equal<Static<typeof empty>, string[]>>;
type _Nil = Expect<Equal<Static<typeof nil>, string | null>>;
type _BlankMap = Expect<Equal<Static<typeof blankMap>, Record<string, number>>>;
// @ts-expect-error An annotation may not redefine the TypeBox item type.
arr(text, { default: [42] });
// @ts-expect-error The default must match the input schema or be null.
nullable(count, { default: "no" });
// @ts-expect-error Map values cannot be widened by an example.
map(text, { examples: [{ key: 1 }] });
type _Texts = Expect<Equal<Static<typeof texts>, string[]>>;
type _Maybe = Expect<Equal<Static<typeof maybe>, string | null>>;
type _Table = Expect<Equal<Static<typeof table>, Record<string, string>>>;
type _Counts = Expect<Equal<Static<typeof counts>, number[]>>;
type _Flags = Expect<Equal<Static<typeof flags>, "on" | null>>;
type _Tags = Expect<Equal<Static<typeof tags>, Record<string, "low">>>;
type _Grid = Expect<Equal<Static<typeof grid>, string[][]>>;
type _Holes = Expect<Equal<Static<typeof holes>, unknown[]>>;

const built = arr(str());
const builtMaybe = nullable(str());
const builtTable = map(num());
const explicit = nullable<string>(str());
type _Built = Expect<Equal<Static<typeof built>, string[]>>;
type _BuiltMaybe = Expect<Equal<Static<typeof builtMaybe>, string | null>>;
type _BuiltTable = Expect<Equal<Static<typeof builtTable>, Record<string, number>>>;
type _Explicit = Expect<Equal<Static<typeof explicit>, string | null>>;
type _ExplicitReturn = Expect<Equal<Static<ReturnType<typeof nullable<string>>>, string | null>>;

declare const branded: Schema<string>;
const fromBrand = arr(branded);
type _FromBrand = Expect<Equal<Static<typeof fromBrand>, string[]>>;

const either = union([text, count]);
const pair = tuple([text, count]);
const row = obj({ name: text, extra: opt(count) });
type _Union = Expect<Equal<Static<typeof either>, string | number>>;
type _Tuple = Expect<Equal<Static<typeof pair>, [string, number]>>;
type _Row = Expect<Equal<Static<typeof row>, { name: string; extra?: number }>>;

const looseArray = arr(widened);
const plainArray = arr(plain);
const plainMaybe = nullable(plain);
type _Widened = Expect<Equal<Static<typeof looseArray>, unknown[]>>;
type _Plain = Expect<Equal<Static<typeof plainArray>, unknown[]>>;
type _PlainNullable = Expect<Equal<Static<typeof plainMaybe>, unknown>>;

export function rejectWrong(
  items: Static<typeof texts>,
  value: Static<typeof maybe>,
  record: Static<typeof table>,
) {
  const first: string = items[0] ?? "";
  const present: string | null = value;
  const entry: string = record["k"] ?? "";
  // @ts-expect-error TypeBox string arrays do not accept numbers.
  items.push(1);
  // @ts-expect-error Nullable TypeBox strings still reject numbers.
  const bad: string | null = 1;
  // @ts-expect-error Record values stay strings.
  record["k"] = 1;
  // @ts-expect-error Widened '~kind' stays unknown.
  const loose: string[] = looseArray;
  // @ts-expect-error Plain JSON Schema stays unknown.
  const raw: string[] = plainArray;
  return { first, present, entry, bad, loose, raw };
}
