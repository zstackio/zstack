# Feature plugins

A feature plugin is a signed `.zpkg` that installs, upgrades and uninstalls on a running cloud from the
License page. It carries up to three parts, each optional: a management node part (Java), a kvmagent part
(Python) and a UI part (Module Federation). It takes effect in one of two ways, which `zpkg_tool.py` decides
when it builds the package and writes to `plugin.yaml` as `activation`:

- `H`, hot loaded: within seconds, without restarting the management nodes. Only for plugins that use nothing
  but the platform classes in `hotload-v2.txt`.
- `R`, with a restart: the management node part is laid into the war while the management nodes are stopped and
  starts with the platform like a built-in module, so it may use any platform class, including what the platform
  registers only when it starts (query APIs, zwatch namespaces, scheduler job types, hooks it reads at start).
  Its kvmagent and UI parts take effect at the same restart. It cannot carry `drivers/`.

| Path | What |
| --- | --- |
| `zpkg_tool.py` | builds, checks, packs and signs a plugin (`zpkg_tool.py --help`) |
| `hotload-v2.txt` | the platform classes hot loading is verified with |
| `template/` | a management node part to start from: Maven project woven with AspectJ, `plugin.yaml` |
| `examples/net-probe/` | a complete plugin: management node and kvmagent parts here, the UI part in zstack-ui-next `packages/products/cloud/feature-plugins/net-probe` |

## Start a plugin

1. Copy `template/` and rename the artifact and the `id` in `plugin.yaml`.
2. A kvmagent part goes to `src/main/zpkg/agent/kvmagent/` and is declared as `kvmagent.plugins`; copy
   `examples/net-probe/src/main/zpkg/agent/` to start.
3. A UI part is a package in zstack-ui-next `packages/products/cloud/feature-plugins/<id>`; copy the net-probe
   one, then run `pnpm install` there so that `pnpm-lock.yaml` lists the new package.

## Build

Prerequisites: JDK 8 and Maven with the platform's artifacts installed (`mvn install` in this repository);
`pnpm install` done in zstack-ui-next.

```
python3 build/feature-plugin/zpkg_tool.py build \
    --plugin-dir build/feature-plugin/examples/net-probe \
    --ui-dir ../zstack-ui-next/packages/products/cloud/feature-plugins/net-probe \
    --platform-war <the unpacked war of each platform build the plugin is for> \
    --key <private key> --out <dir>
```

It runs `mvn clean package` and `pnpm run build`, checks the result against the SDK rules, decides `R` or `H`
and prints why, then packs and signs it. A plugin is `R` when it references a platform class off
`hotload-v2.txt` (`startup-reference`) or has a class the platform registers only at start
(`startup-registration`). Without `--key` the package is unsigned.

A package is bound to the platform builds it was checked against. `plugin.yaml` lists them as
`platform.builds`, each `<version>@<the first 12 hex of the zstack commit>` as the war's `VERSION` and
`git-commit` give it (e.g. `5.5.48@f51ec9fa3171`), and `--platform-war` names the war of each. The check reads
the methods and fields the plugin uses from each build's classes, so a package that would fail to link on a
build is refused there (`missing-member`, `missing-class`); zstack-ctl installs it only on a listed build.

## Test

- zpkg_tool: `python3 -m unittest test_zpkg_tool` in this directory.
- kvmagent part of the example:
  `PYTHONPATH=src/main/zpkg/agent/kvmagent python3 -m unittest discover -s src/test/python` in `examples/net-probe`.
- On a test environment: a package signed with a key whose public key is not in the war's
  `WEB-INF/classes/featurePluginKeys/` installs only with `featurePlugin.allowUnsigned = true` in
  `zstack.properties`. Upload and install it on the License page; a higher version upgrades it in place.
- Install and uninstall through the License page or the API: `zstack-ctl plugin install` on a running node
  does not load the plugin until the next plugin operation or restart.
