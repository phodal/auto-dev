import type { Static } from "./builders.mjs";

export type JsonSchema = boolean | object;

export type FormatCheck = (value: string) => boolean;

export interface CompileOptions {
  readonly draft?: "2020-12" | "7";
  readonly formats?: Readonly<Record<string, FormatCheck>>;
  readonly schemas?: Readonly<Record<string, JsonSchema>>;
  readonly coerce?: boolean;
  readonly unresolvedRefs?: "throw" | "reject";
}

export interface ValidationError {
  readonly path: string;
  readonly keyword: string;
  readonly message: string;
}

export type ParseResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly errors: ValidationError[] };

export type Check = (value: unknown) => boolean;

export declare class Validator<T = unknown> {
  protected constructor();
  readonly check: (value: unknown) => value is T;
  errors(value: unknown): ValidationError[];
  validate(value: unknown): ParseResult<T>;
}

export declare class CoercingValidator<T = unknown> extends Validator<T> {
  coerce(value: unknown): unknown;
  parse(value: unknown): ParseResult<T>;
}

export declare function compile<S extends JsonSchema>(
  schema: S,
  options: CompileOptions & { readonly coerce: true },
): CoercingValidator<Static<S>>;
export declare function compile<S extends JsonSchema>(schema: S, options?: CompileOptions): Validator<Static<S>>;
