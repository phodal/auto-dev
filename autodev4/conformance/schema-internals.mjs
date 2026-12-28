// Pi's TypeBox tests instantiate these two internal classes directly.
// Compile the document once and expose the same KMP pass that normal coercion uses.
import { jsCompileSchema } from "../schema/build/dist/js/developmentLibrary/autodev3-schema.mjs";

export class Compiler {
  constructor(schema, options) {
    this.compiled = jsCompileSchema(schema, options);
  }
}

export class Coercer {
  constructor(compiler) {
    this.compiled = compiler.compiled;
  }
  convertOnly(value) {
    return this.compiled.convertOnly(value);
  }
}
