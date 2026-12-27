// Strict type client for schema Static<>, builders and compile(). No TypeBox import.
import {
  arr, bigint, bool, bytes, compile, int, lit, map, nul, nullable, num, obj, oneOf, opt,
  recursive, str, tuple, union, unknown, unsafe,
  type CoercingValidator, type Schema, type Static, type ValidationError, type Validator,
} from "../../schema/js/index.mjs";

type Equal<X, Y> =
  (<T>() => T extends X ? 1 : 2) extends
  (<T>() => T extends Y ? 1 : 2) ? true : false;
type Assert<T extends true> = T;
type IsAny<T> = 0 extends 1 & T ? true : false;

type TString = { readonly "~kind": "String"; readonly type: "string" };
type TNumber = { readonly "~kind": "Number"; readonly type: "number" };
type TInteger = { readonly "~kind": "Integer"; readonly type: "integer" };
type TBoolean = { readonly "~kind": "Boolean"; readonly type: "boolean" };
type TNull = { readonly "~kind": "Null"; readonly type: "null" };
type TUnknown = { readonly "~kind": "Unknown" };
type TAny = { readonly "~kind": "Any" };
type TBigInt = { readonly "~kind": "BigInt"; readonly type: "bigint" };
type TUndefined = { readonly "~kind": "Undefined"; readonly type: "undefined" };
type TLiteral<V> = { readonly "~kind": "Literal"; readonly const: V };
type TUnsafe<T> = { readonly "~unsafe": T };
type TOptional<S> = S & { readonly "~optional": true };
type TReadonly<S> = S & { readonly "~readonly": true };
type TArray<I> = { readonly "~kind": "Array"; readonly items: I };
type TUnion<B extends readonly unknown[]> = { readonly "~kind": "Union"; readonly anyOf: B };
type TEnum<V extends readonly unknown[]> = { readonly "~kind": "Enum"; readonly enum: V };
type TTuple<I extends readonly unknown[]> = { readonly "~kind": "Tuple"; readonly items: I };
type TRecord<P> = { readonly "~kind": "Record"; readonly patternProperties: P };
type TObject<P> = { readonly "~kind": "Object"; readonly properties: P };
type TIntersect = { readonly "~kind": "Intersect"; readonly allOf: readonly unknown[] };

const message = union([
  obj({ kind: lit("text"), text: str() }),
  obj({ kind: lit("image"), url: str(), alt: opt(str()) }),
]);
const pair = tuple([str(), arr(int())]);
const metric = nullable(bigint({ minimum: 0n }));
type Usage = { input: number; output: number };
const usage = unsafe<Usage>();
const level = unsafe<"low" | "high">({ type: "string", enum: ["low", "high"] });
const status = obj({ usage: nullable(usage), level });
type Tree = { name: string; children: Tree[] };
type List = { value: number; next: List | null };
const tree = recursive<Tree>("Tree", (self) => obj({ name: str(), children: arr(self) }));
const list = recursive<List>("List", (self) => obj({ value: num(), next: nullable(self) }));
const both = obj({ tree, list: opt(list) });
const point = obj({ x: num(), y: num(), label: opt(str()) });
type Point = { x: number; y: number; label?: string };

const leaves = {
  s: str({ minLength: 1, pattern: "^a", format: "email" }),
  n: num({ minimum: 0 }),
  i: int({ maximum: 9 }),
  b: bool(),
  z: nul(),
  u: unknown(),
  raw: bytes({ maxLength: 8 }),
  lit: lit(3),
  one: oneOf(["read", "write"] as const),
  rec: map(num()),
  open: obj({ a: str() }, { open: true }),
};

function acceptBuilder<S extends Schema>(schema: S): Static<S> {
  return schema as unknown as Static<S>;
}

const plain = compile(obj({ n: num() }));
const coercing = compile(obj({ n: num() }), { coerce: true });
const counted = compile(obj({ count: num(), tags: arr(str()) }), { coerce: true });
const parsed = counted.parse({ count: "42", tags: "a" });
const validated = compile(obj({ count: num(), tags: arr(str()) })).validate({ count: 42, tags: ["a"] });

type TbObject = TObject<{
  path: TString;
  offset: TOptional<TInteger>;
  id: TReadonly<TString>;
  tag: TReadonly<TOptional<TLiteral<"x">>>;
}>;
type TbNested = TObject<{
  edits: TArray<TObject<{ oldText: TString; newText: TString }>>;
  mode: TUnion<[TLiteral<"text">, TLiteral<"binary">, TNull]>;
  env: TRecord<{ "^.*$": TUnion<[TString, TNumber]> }>;
  counts: TRecord<{ "^-?(?:0|[1-9][0-9]*)$": TBoolean }>;
}>;
const tbCompiled = compile({
  "~kind": "Object",
  properties: { n: { "~kind": "Number" }, s: { "~kind": "String", "~optional": true } },
} as TObject<{ n: TNumber; s: TOptional<TString> }>, { coerce: true });
const tbParsed = tbCompiled.parse({ n: "1" });

export type SchemaStaticChecks = [
  Assert<Equal<Static<typeof message>,
    { kind: "text"; text: string } | { kind: "image"; url: string; alt?: string }>>,
  Assert<Equal<Static<typeof pair>, [string, number[]]>>,
  Assert<Equal<Static<ReturnType<typeof nullable<string>>>, string | null>>,
  Assert<Equal<Static<{ type: "string" }>, unknown>>,
  Assert<Equal<Static<true>, unknown>>,
  Assert<Equal<Static<typeof metric>, bigint | null>>,
  Assert<Equal<Static<typeof status>, { usage: Usage | null; level: "low" | "high" }>>,
  Assert<Equal<typeof tree, Schema<Tree>>>,
  Assert<Equal<Static<typeof both>, { tree: Tree; list?: List }>>,
  Assert<Equal<Static<typeof point>, Point>>,
  Assert<Equal<Static<typeof leaves.s>, string>>,
  Assert<Equal<Static<typeof leaves.n>, number>>,
  Assert<Equal<Static<typeof leaves.i>, number>>,
  Assert<Equal<Static<typeof leaves.b>, boolean>>,
  Assert<Equal<Static<typeof leaves.z>, null>>,
  Assert<Equal<Static<typeof leaves.u>, unknown>>,
  Assert<Equal<Static<typeof leaves.raw>, Uint8Array>>,
  Assert<Equal<Static<typeof leaves.lit>, 3>>,
  Assert<Equal<Static<typeof leaves.one>, "read" | "write">>,
  Assert<Equal<Static<typeof leaves.rec>, Record<string, number>>>,
  Assert<Equal<Static<typeof leaves.open>, { a: string }>>,
  Assert<Equal<ReturnType<typeof acceptBuilder<Schema<string>>>, string>>,
  Assert<Equal<typeof plain, Validator<{ n: number }>>>,
  Assert<Equal<typeof coercing, CoercingValidator<{ n: number }>>>,
  Assert<Equal<ReturnType<typeof coercing.parse>,
    | { readonly ok: true; readonly value: { n: number } }
    | { readonly ok: false; readonly errors: ValidationError[] }>>,
  Assert<Equal<Extract<typeof parsed, { ok: true }>["value"], { count: number; tags: string[] }>>,
  Assert<Equal<Extract<typeof validated, { ok: true }>["value"], { count: number; tags: string[] }>>,
  Assert<Equal<Static<TString>, string>>,
  Assert<Equal<Static<TNumber>, number>>,
  Assert<Equal<Static<TInteger>, number>>,
  Assert<Equal<Static<TBoolean>, boolean>>,
  Assert<Equal<Static<TNull>, null>>,
  Assert<Equal<Static<TUnknown>, unknown>>,
  Assert<IsAny<Static<TAny>>>,
  Assert<Equal<Static<TLiteral<"add">>, "add">>,
  Assert<Equal<Static<TUnsafe<"a" | "b">>, "a" | "b">>,
  Assert<Equal<Static<TBigInt>, bigint>>,
  Assert<Equal<Static<TUndefined>, undefined>>,
  Assert<Equal<Static<TbObject>, { path: string; offset?: number; readonly id: string; readonly tag?: "x" }>>,
  Assert<Equal<Static<TObject<{}>>, object>>,
  Assert<Equal<Static<TbNested>, {
    edits: { oldText: string; newText: string }[];
    mode: "text" | "binary" | null;
    env: Record<string, string | number>;
    counts: Record<number, boolean>;
  }>>,
  Assert<Equal<Static<TEnum<["a", "b", 3]>>, "a" | "b" | 3>>,
  Assert<Equal<Static<TTuple<[TNumber, TUnion<[TNumber, TNull]>]>>, [number, number | null]>>,
  Assert<Equal<
    Static<TObject<{ points: TArray<TTuple<[TString, TEnum<["x", "y"]>]>> }>>,
    { points: [string, "x" | "y"][] }
  >>,
  Assert<Equal<Static<TUnion<[TBigInt, TNull]>>, bigint | null>>,
  Assert<Equal<Static<TIntersect>, unknown>>,
  Assert<Equal<Static<TObject<{ both: TIntersect; name: TString }>>, { both: unknown; name: string }>>,
  Assert<Equal<Extract<typeof tbParsed, { ok: true }>["value"], { n: number; s?: string }>>,
];

export function checkPoint(value: unknown): Point {
  const { check } = compile(point);
  if (!check(value)) throw new Error("expected a point");
  const narrowed: Point = value;
  value.x + value.y;
  return narrowed;
}

export function rejectWrong(value: Point, plainValue: Static<{ type: "string" }>) {
  // @ts-expect-error Required builder properties stay required.
  const missing: Point = { x: 1 };
  // @ts-expect-error Optional TypeBox literals remain a closed union.
  const tag: Static<TbObject>["tag"] = "y";
  // @ts-expect-error Plain JSON Schema stays unknown.
  const asString: string = plainValue;
  return { missing, tag, asString, value };
}
