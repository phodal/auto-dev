import {
  arr, bigint, bool, bytes, int, lit, map, nul, nullable, num, obj, oneOf, opt, recursive,
  str, tuple, union, unknown, unsafe,
  type Optional, type Schema, type Static, type StaticObject,
} from "../../schema/js/builders.mjs";

type Equal<A, B> = (<T>() => T extends A ? 1 : 2) extends (<T>() => T extends B ? 1 : 2) ? true : false;
type Expect<T extends true> = T;

const message = union([
  obj({ kind: lit("text"), text: str() }),
  obj({ kind: lit("image"), url: str(), alt: opt(str()) }),
]);
type Message = Static<typeof message>;
type _Message = Expect<Equal<Message, { kind: "text"; text: string } | { kind: "image"; url: string; alt?: string }>>;

const pair = tuple([str(), arr(int())]);
type _Pair = Expect<Equal<Static<typeof pair>, [string, number[]]>>;
type _Nullable = Expect<Equal<Static<ReturnType<typeof nullable<string>>>, string | null>>;
type _Plain = Expect<Equal<Static<{ type: "string" }>, unknown>>;

const metric = nullable(bigint({ minimum: 0n }));
type _Metric = Expect<Equal<Static<typeof metric>, bigint | null>>;

type Usage = { input: number; output: number };
const usage = unsafe<Usage>();
const level = unsafe<"low" | "high">({ type: "string", enum: ["low", "high"] });
const status = obj({ usage: nullable(usage), level });
type _Status = Expect<Equal<Static<typeof status>, { usage: Usage | null; level: "low" | "high" }>>;

type Tree = { name: string; children: Tree[] };
const tree: Schema<Tree> = recursive<Tree>("Tree", (self) => obj({ name: str(), children: arr(self) }));
type List = { value: number; next: List | null };
const list = recursive<List>("List", (self) => obj({ value: num(), next: nullable(self) }));
const both = obj({ tree, list: opt(list) });
type _Both = Expect<Equal<Static<typeof both>, { tree: Tree; list?: List }>>;

const point = obj({ x: num(), y: num(), label: opt(str()) });
type Point = Static<typeof point>;
type _Point = Expect<Equal<Point, { x: number; y: number; label?: string }>>;
const pointFields: StaticObject<{ x: Schema<number>; y: Schema<number>; label: Optional<Schema<string>> }> = {
  x: 1, y: 2,
};

const leaves: [
  Schema<string>, Schema<number>, Schema<number>, Schema<boolean>, Schema<null>, Schema<unknown>, Schema<3>, Schema<Uint8Array>,
] = [str(), num(), int(), bool(), nul(), unknown(), lit(3), bytes({ maxLength: 8 })];

const mode = oneOf(["read", "write"] as const);
type _Mode = Expect<Equal<Static<typeof mode>, "read" | "write">>;
const table = map(num());
type _Table = Expect<Equal<Static<typeof table>, Record<string, number>>>;

export function checkContracts() {
  const value: unknown = { x: 1, y: 2 };
  const accepted = value as Point;
  accepted.x + accepted.y;
  accepted.label?.toUpperCase();
  const text: Static<ReturnType<typeof str>> = "ok";
  tree;
  status;
  leaves;
  pointFields;
  message;
  // @ts-expect-error Static of str() is string.
  const notText: Static<ReturnType<typeof str>> = 1;
  // @ts-expect-error Required object fields cannot be omitted from Static.
  const missing: Point = { y: 2 };
  // @ts-expect-error Optional properties still keep their value type.
  const badLabel: Point = { x: 1, y: 2, label: 3 };
  // @ts-expect-error lit() accepts only string, number, boolean or null.
  lit({ n: 1 });
  return { text, notText, missing, badLabel };
}
