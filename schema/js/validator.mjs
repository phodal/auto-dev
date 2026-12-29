import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-schema.mjs";

function requireKernel() {
  if (typeof kotlin.jsCompileSchema !== "function") {
    throw new Error("Compiled Kotlin schema validator is required");
  }
}

requireKernel();

export class Validator {
  constructor(kernel) {
    if (kernel == null || typeof kernel.check !== "function") {
      throw new Error("Compiled Kotlin schema validator is required");
    }
    this.check = kernel.check;
    this.errors = (value) => kernel.errors(value);
    this.validate = (value) => kernel.validate(value);
  }
}

export class CoercingValidator extends Validator {
  constructor(kernel) {
    super(kernel);
    this.coerce = (value) => kernel.coerce(value);
    this.parse = (value) => kernel.parse(value);
  }
}

export function compile(schema, options) {
  requireKernel();
  const kernel = kotlin.jsCompileSchema(schema, options);
  return options?.coerce === true ? new CoercingValidator(kernel) : new Validator(kernel);
}
