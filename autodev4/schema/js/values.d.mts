export type FormatCheck = (value: string) => boolean;

/** Structural equality of JS values, matching Pi schema equal(). */
export declare function equal(left: unknown, right: unknown): boolean;

/** JSON Schema 2020-12 format checks plus url and json-pointer-uri-fragment. */
export declare const formats: Readonly<Record<string, FormatCheck>>;
