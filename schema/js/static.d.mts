// TypeBox 1.x static types from '~kind' / '~optional' / '~readonly' / '~unsafe', without importing TypeBox.
// Unmapped kinds (Intersect, Cyclic, Ref, ...) are unknown. Tuple elements ignore Optional/Rest/Readonly marks.

import type { Static } from "./builders.mjs";

/** Value type of a TypeBox schema by '~kind', or its Type.Unsafe type; unknown for other kinds. */
export type TypeBoxStatic<S> = S extends { readonly "~kind": infer K }
  ? KindStatic<S, K>
  : S extends { readonly "~unsafe": infer T }
    ? T
    : unknown;

interface Primitives {
  String: string;
  Number: number;
  Integer: number;
  Boolean: boolean;
  Null: null;
  BigInt: bigint;
  Undefined: undefined;
  Unknown: unknown;
  Any: any;
}

type KindStatic<S, K> = K extends keyof Primitives
  ? Primitives[K]
  : K extends "Literal"
    ? S extends { readonly const: infer V }
      ? V
      : unknown
    : K extends "Array"
      ? S extends { readonly items: infer I }
        ? Static<I>[]
        : unknown
      : K extends "Object"
        ? S extends { readonly properties: infer P }
          ? ObjectStatic<P>
          : unknown
        : K extends "Union"
          ? S extends { readonly anyOf: readonly (infer B)[] }
            ? Static<B>
            : unknown
          : K extends "Record"
            ? S extends { readonly patternProperties: infer P }
              ? Record<RecordKey<keyof P>, Static<P[keyof P]>>
              : unknown
            : K extends "Enum"
              ? S extends { readonly enum: readonly (infer V)[] }
                ? V
                : unknown
              : K extends "Tuple"
                ? S extends { readonly items: infer I extends readonly unknown[] }
                  ? { -readonly [N in keyof I]: Static<I[N]> }
                  : unknown
                : unknown;

type Optional = { readonly "~optional": true };

type Readonly = { readonly "~readonly": true };

// Empty properties are `object`. '~optional' may be omitted; '~readonly' is readonly.
type ObjectStatic<P> = keyof P extends never
  ? object
  : Simplify<
      { -readonly [K in keyof P as P[K] extends Optional | Readonly ? never : K]: Static<P[K]> } & {
        -readonly [K in keyof P as P[K] extends Optional ? (P[K] extends Readonly ? never : K) : never]?: Static<
          P[K]
        >;
      } & {
        readonly [K in keyof P as P[K] extends Readonly ? (P[K] extends Optional ? never : K) : never]: Static<
          P[K]
        >;
      } & {
        readonly [K in keyof P as P[K] extends Optional ? (P[K] extends Readonly ? K : never) : never]?: Static<
          P[K]
        >;
      }
    >;

type Simplify<T> = { [K in keyof T]: T[K] } & {};

// Integer and number key patterns type as number; every other pattern types as string.
type RecordKey<Pattern> = Pattern extends "^-?(?:0|[1-9][0-9]*)$" | "^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?$"
  ? number
  : string;
