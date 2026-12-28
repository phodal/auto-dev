import type { TypeBoxStatic } from "./static.mjs";

declare const STATIC: unique symbol;
declare const OPTIONAL_TYPE: unique symbol;

export type Schema<T = unknown> = { readonly [keyword: string]: unknown } & { readonly [STATIC]?: T };

// TypeBox is tested first: a builder-brand fallback through TypeBoxStatic would leave Static<S>
// of a generic S (constrained to builder schemas) unresolved against its constraint.
export type Static<S> = S extends { readonly "~kind": unknown } | { readonly "~unsafe": unknown }
  ? TypeBoxStatic<S>
  : S extends { readonly [STATIC]?: infer T }
    ? unknown extends T
      ? unknown
      : T
    : unknown;

export interface Annotations<T = unknown> {
  readonly title?: string;
  readonly description?: string;
  readonly examples?: readonly T[];
  readonly deprecated?: boolean;
  readonly default?: T;
}

export interface LengthBounds {
  readonly minLength?: number;
  readonly maxLength?: number;
}

export interface NumberBounds {
  readonly minimum?: number;
  readonly maximum?: number;
  readonly exclusiveMinimum?: number;
  readonly exclusiveMaximum?: number;
  readonly multipleOf?: number;
}

export interface BigintBounds {
  readonly minimum?: bigint;
  readonly maximum?: bigint;
  readonly exclusiveMinimum?: bigint;
  readonly exclusiveMaximum?: bigint;
  readonly multipleOf?: bigint;
}

export declare function str(
  options?: Annotations<string> & LengthBounds & { readonly pattern?: string; readonly format?: string },
): Schema<string>;
export declare function num(options?: Annotations<number> & NumberBounds): Schema<number>;
export declare function int(options?: Annotations<number> & NumberBounds): Schema<number>;
export declare function bigint(options?: Annotations<bigint> & BigintBounds): Schema<bigint>;
export declare function bool(options?: Annotations<boolean>): Schema<boolean>;
export declare function nul(options?: Annotations<null>): Schema<null>;
export declare function unknown(options?: Annotations): Schema<unknown>;
export declare function bytes(options?: Annotations<Uint8Array> & LengthBounds): Schema<Uint8Array>;

export declare function lit<const V extends string | number | boolean | null>(
  value: V,
  options?: Annotations<V>,
): Schema<V>;
export declare function oneOf<const V extends readonly (string | number | boolean | null)[]>(
  values: V,
  options?: Annotations<V[number]>,
): Schema<V[number]>;
export declare function union<const S extends readonly Schema[]>(
  schemas: S,
  options?: Annotations<Static<S[number]>>,
): Schema<Static<S[number]>>;

// TypeBox schemas have no STATIC brand, so Schema<T> infers T as unknown.
// Infer the value from Static<S> for TypeBox shapes, and keep nullable<string>.
type TypeBoxSchema = { readonly "~kind": unknown } | { readonly "~unsafe": unknown };
type InferValue<S> = [S] extends [TypeBoxSchema]
  ? Static<S>
  : [S] extends [Schema<infer V>]
    ? V
    : S;
type SchemaArg<S, T> = [S] extends [Schema | TypeBoxSchema] ? S : Schema<T>;

export declare function nullable<S, T = InferValue<S>>(
  schema: SchemaArg<S, T>,
  options?: Annotations<NoInfer<T> | null>,
): Schema<T | null>;
export declare function arr<S, T = InferValue<S>>(
  items: SchemaArg<S, T>,
  options?: Annotations<NoInfer<T>[]> & {
    readonly minItems?: number;
    readonly maxItems?: number;
    readonly uniqueItems?: boolean;
  },
): Schema<T[]>;
export declare function tuple<const S extends readonly Schema[]>(
  items: S,
  options?: Annotations<{ -readonly [K in keyof S]: Static<S[K]> }>,
): Schema<{ -readonly [K in keyof S]: Static<S[K]> }>;
export declare function map<S, T = InferValue<S>>(
  value: SchemaArg<S, T>,
  options?: Annotations<Record<string, NoInfer<T>>>,
): Schema<Record<string, T>>;
export declare function unsafe<T>(schema?: Schema): Schema<T>;
export declare function recursive<T>(id: string, build: (self: Schema<T>) => Schema<T>): Schema<T>;

export declare class Optional<S extends Schema = Schema> {
  declare readonly [OPTIONAL_TYPE]?: S;
  readonly schema: S;
  constructor(schema: S);
}
export declare function opt<S extends Schema>(schema: S): Optional<S>;

export type Properties = { readonly [name: string]: Schema | Optional };

type Simplify<T> = { [K in keyof T]: T[K] } & {};

export type StaticObject<P extends Properties> = Simplify<
  { -readonly [K in keyof P as P[K] extends Optional ? never : K]: Static<P[K]> } & {
    -readonly [K in keyof P as P[K] extends Optional ? K : never]?: P[K] extends Optional<infer S>
      ? Static<S>
      : never;
  }
>;

export declare function obj<const P extends Properties>(
  properties: P,
  options?: Annotations<StaticObject<P>> & { readonly open?: boolean },
): Schema<StaticObject<P>>;
