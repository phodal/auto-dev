// Kotlin/Wasm runs a shared Webpack CLI, but its generated config constructs
// plugins using the project's npm tree. Webpack plugins must use the same
// module instance as the compiler, even when both versions match.
if (process.env.KOTLIN_TOOLING_DIR && config.experiments?.asyncWebAssembly) {
    const projectWebpack = require('webpack');
    const pluginOptions = {
        DefinePlugin: 'definitions',
        SourceMapDevToolPlugin: 'options'
    };

    config.plugins = config.plugins.map(plugin => {
        const name = plugin.constructor.name;
        const optionsKey = pluginOptions[name];
        if (!optionsKey || plugin.constructor !== projectWebpack[name]) return plugin;

        return {
            apply(compiler) {
                const CompilerPlugin = compiler.webpack[name];
                if (CompilerPlugin === plugin.constructor) {
                    plugin.apply(compiler);
                } else {
                    new CompilerPlugin(plugin[optionsKey]).apply(compiler);
                }
            }
        };
    });
}
