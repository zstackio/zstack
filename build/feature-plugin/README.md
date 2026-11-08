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

## Plugins taking effect with a restart

- Installing, upgrading or uninstalling an `R` plugin marks it `PendingRestart`; the management nodes take it
  when they restart: "立即重启生效" on the License page or `zstack-ctl plugin apply` on a node stops all nodes,
  starts them again and records the result in `<dataDir>/feature-plugins/apply-result.json`.
- Any start of a management node lays in the plugins waiting for a restart on that node alone: a node restarted
  by zstack-hamon, a host reboot or `zstack-ctl restart_node` runs them while the other nodes do not. The License
  page then lists such a plugin as waiting for a restart with the nodes that already run it; "立即重启生效" (or
  `zstack-ctl plugin apply`) brings all nodes to the same plugins.
- An `R` plugin's database migrations (`mn.migrations`) run at install, while the nodes keep running the
  installed version until the restart: they may only add tables, indexes and columns that are nullable or have a
  default. `zpkg_tool.py` refuses a statement that drops, renames or changes a table or column
  (`restart-migration`).
- If the first node `plugin apply` starts cannot start with the changes (a bean or a `@StaticInit` fails), apply
  stops it, puts those plugins back to what the nodes ran (the package each booted with, or no plugin; tables and
  data stay) and starts all nodes without them; `apply-result.json` and the License page name the changes undone.
  A node started otherwise that cannot start with a plugin is recovered from the command line:
  `zstack-ctl plugin uninstall <id> --rollback` on one node (the database is shared), then `zstack-ctl start_node`
  (`zsha2 start-node` on a zsha2 pair) on each node.

## Test

- zpkg_tool: `python3 -m unittest test_zpkg_tool` in this directory.
- kvmagent part of the example:
  `PYTHONPATH=src/main/zpkg/agent/kvmagent python3 -m unittest discover -s src/test/python` in `examples/net-probe`.
- On a test environment: a package signed with a key whose public key is not in the war's
  `WEB-INF/classes/featurePluginKeys/` installs only with `featurePlugin.allowUnsigned = true` in
  `zstack.properties`. Upload and install it on the License page; a higher version upgrades it in place.
- Install and uninstall through the License page or the API: `zstack-ctl plugin install` on a running node
  does not load the plugin until the next plugin operation or restart.
