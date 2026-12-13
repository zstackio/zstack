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
| `zpkg_tool.py` | builds, checks, packs and signs a plugin; `gen-contract-list` lists a platform's contract classes (`zpkg_tool.py --help`) |
| `hotload-v2.txt` | the platform classes hot loading is verified with |
| `contract-services.txt` | the platform services and extension interfaces of the plugin contract, kept by hand |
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

It runs `mvn clean package` and `pnpm run build`, checks the result against the SDK rules, decides `R` or `H` and
prints why, then packs and signs it. A plugin is `R` when it references a platform class off `hotload-v2.txt`
(`startup-reference`) or has a class the platform registers only at start (`startup-registration`). A class its
annotations name counts as a reference too: an annotation type, and a class or an enum given as an annotation's
value, in nested annotations and arrays as well (`jdeps` reports only the types of the visible annotations); type
annotations (on a use of a type) are not read. Without `--key` the package is unsigned.

A package is bound to the platform builds it was checked against. `plugin.yaml` lists them as
`platform.builds`, each `<version>@<the first 12 hex of the zstack commit>` as the war's `VERSION` and
`git-commit` give it (e.g. `5.5.48@f51ec9fa3171`), and `--platform-war` names the war of each. The check reads
the methods and fields the plugin uses from each build's classes, so a package that would fail to link on a
build is refused there (`missing-member`, `missing-class`); zstack-ctl installs it only on a listed build.

### Contract mode

A plugin may instead require the plugin contract of the platform: `requires.contract: ">=1.0"` in `plugin.yaml`,
no `requires.sdk`, no `platform.builds`. It installs on any platform whose contract has the same major and at
least that minor (`GET /feature-plugins` shows it as `contractVersion`). `zpkg_tool.py` refuses `platform.builds`
(`contract-platform-builds`), a required id ending with `-module` (`contract-module-requirement`) and RBAC uses
beyond admin-only APIs (`contract-non-admin-permission`); a node refuses to load an API not in `adminOnlyAPIs`.

A minor version of the contract only adds to it: a plugin requiring `>=1.0` keeps loading on a 1.1 platform, and a
plugin that uses something 1.1 adds requires `>=1.1`. Contract 1.1 adds hooks: interfaces of
`org.zstack.header.plugin.contract` and functions of `kvmagent/kvmagent/sdk.py` by which a plugin is told of or
takes part in platform operations: `MessageDoneHook` ("Told when an API is done") and `sdk.register_before_command`
/ `sdk.register_after_command` ("Agent command hooks"); and platform registries that take a plugin's own
declarations when it loads and drop them when it is unloaded: `@BindResourceConfig` ("Per-resource settings"),
`@TagDefinition` ("System tags on existing operations") and `@Inventory` with the query APIs over it ("Query APIs of
a plugin"); the page slots `list.column`, `detail.field` and `form.field` ("Page slots"); and the page channel's
writes of the plugin's own per-resource settings ("Plugin pages call the management node"); and one question about the
platform's license, `PlatformLicenseQuery` of `org.zstack.header.plugin.sdk` ("Licensed platform capabilities"). The
kvmagent of a host provides the contract too: a host whose kvmagent is older than the platform's refuses an agent part
requiring `>=1.1` until it is reconnected (see "Hosts that refuse or fail a plugin's kvmagent part").

Contract 1.2 adds hooks on VM and host operations, each with a time bound, and what a plugin needs for secrets and two
more page slots: the agent's VM definition contribution and host facts, now bounded
(`sdk.register_vm_xml_contributor`, `sdk.register_host_fact_provider`, "VM definition and host facts"); data for the
agent part with an agent command (`AgentCommandPayload`, "Data for the agent part"); the host connect check, now
bounded (`HostConnectHook`, "Host connect check"); host candidates (`HostCandidateFilter`, "Host candidates"); the
migration check (`VmMigrationCheck`, "Migration check"); steps in VM operations (`VmOperationStep`, "Steps in VM
operations"); secrets: an encrypted column of a plugin's own table, and the rule that a secret goes through a
`@NoLogging` field of the plugin's own API ("Secrets"); and the page slots `form.field` on `CreateVmInstance` and
`detail.field` on `Cluster` ("Page slots"); and what a plugin needs to hear platform events: the data classes nested
in the `*CanonicalEvents` classes and the callback types of `EventFacade` ("Platform events"); and the public data
classes whose outermost class is a message, so that a plugin guarding its own setting reads every API that writes it, a
batch one too. With it comes one platform behaviour: a host whose kvmagent provides contract 1.2 keeps packet-filter
rule counters across the agent's own restores of its tables.

Contract 1.3 adds what a plugin needs to protect the secrets it is given and to talk to its pages: system tags of a
plugin marked sensitive (`@SensitiveTag`, "System tags on existing operations"); a plugin's setting declared secret
(`<secret>true</secret>` in its `globalConfig` XML, "Secrets"); the question whether the platform stores secrets
encrypted (`PlatformEncryptionQuery` of `org.zstack.header.plugin.sdk`, "Secrets" 1); a guest command whose text and
output are logged nowhere (`GuestToolsExecuteCommandMsg.secretCommand`, "Secrets" 3); fields of an agent part's reply
kept out of the logs (`sdk.mask_reply_fields`, "Data for the agent part"); a read with a body, the management node
refusing as a read an API that is not a synchronous one ("Plugin pages call the management node"); the outcome
of the submit told to a `form.field` slot ("Page slots"); and plugin texts shown in the caller's language (a stored
reason kept as an `ErrorCode`, "Query APIs of a plugin"; an in-use check's message in each page locale, "Plugins
taking effect with a restart").

A contract plugin never takes effect with a restart. It may reference only the platform classes of the contract; any
other reference is refused (`contract-reference`), and so is a class the platform registers only at start
(`contract-startup-registration`; a `@TagDefinition` class, an `@Inventory` class and a query API are not ones in
contract mode: the platform takes them at load; a resource type of the plugin's own, a `ResourceVO`, still is). The
contract classes are generated from each checked war's `WEB-INF/lib` by category (`zpkg_tool.py gen-contract-list
--platform-lib <war>/WEB-INF/lib [--out FILE]` prints them):

| category | classes |
| --- | --- |
| agent command definitions | a top-level class named `*Commands` without a static method that is not private, and the classes nested in it |
| messages | subclasses of `org.zstack.header.message.Message` |
| constants and settings | classes annotated as global config, global property or system tag definitions; `*Constant`, `*Constants`, `*CanonicalEvents`; `org.zstack.utils.clouderrorcode`; enums named `*Errors` |
| data structures | classes annotated as entities, metamodels, mapped super classes or inventories; `*Inventory`; enums; `*Struct`, `*Spec`, `*TO`; the classes nested in a `*CanonicalEvents` class (the data its events carry); the public classes whose outermost class is a message (the data it carries, as `APIUpdateResourceConfigsMsg.ResourceConfigAO`), not anonymous, local or synthetic ones |

Left out are the Java client SDK (`org.zstack.sdk`), implementation classes (a top-level class named `*Impl`,
`*Base`, `*Factory`, `*Flow`, `*Manager` or `*Host` and the classes nested in it), the classes AspectJ weaving
generates (`$AjcClosure<n>`) and interfaces named `*ExtensionPoint`. A nested class is listed only when its
outermost class is in the contract too, by a category or by an allow line of `contract-services.txt`: a plugin
using a nested class references its outer class as well, and that reference is checked. So the enums nested in an
`*ExtensionPoint` interface are listed only once a line admits the interface. The platform services and the
extension interfaces whose hot loaded implementations the platform calls are listed by hand in
`contract-services.txt`. A pattern there with `*` never admits an interface named `*ExtensionPoint`, only a line
naming it does. The `!` lines apply when a package is checked, not to the list `gen-contract-list` prints: a
class it prints may still be taken off (`KVMAgentCommands$StartVmCmd`), and a `!` pattern ending with `*` (as
`VmInstanceSpec*`) takes the nested classes off too. Third-party libraries the platform bundles but the services
file does not name are refused: a plugin carries its own copy. `org.springframework.*` is admitted whole, so a
bean looked up through `ApplicationContext.getBean`, like a class reached by reflection, is a way around the list
the check cannot see.

Besides its classes, the platform keeps data for plugins to read. An IAM2 project retiring by a time based policy
(`<means> at <date>` or `<means> after <duration>`) has the system attribute `__RetireDate__`
(`IAM2Constant.PROJECT_RETIRE_DATE_ATTRIBUTE`, a row of `IAM2ProjectAttributeVO`): when the platform retires it, as
`yyyy-MM-dd HH:mm:ss` in the management node's time zone, to the second. The node holding the project's retire
timer writes it each time it starts the count, which for a duration policy happens again whenever a management node
starts, stops or joins, so the value can move. With two management nodes the platform itself can hold two timers
for one project for a while (after a node starts, stops or joins, or after a policy change, the other node's timer
keeps running); the attribute then holds the date of the timer armed last, and the project retires at the earlier
of the two. It can also be absent while such a leftover timer on the other node still retires the project (after a
switch to a policy by spending on the project's node). On platforms with several management nodes, treat the date
as the latest time: the platform may retire the project earlier in these windows. It is absent without a time based
policy, once the project is retired, for a project a `DeleteProject` policy deleted (the policy stays, the attribute
does not), for a moment after a policy is first set, and on a platform built before this attribute (contract 1.0
platforms of that time do not write it: a plugin then has no retire time to show). The constant is a compile-time
constant, so a plugin's package carries the name itself and the packer's reference check does not see this
dependency. Read it through `Q` (JPA), not plain SQL: the value may be encrypted at rest.

### Told when an API is done

A bean of the plugin that implements `org.zstack.header.plugin.contract.MessageDoneHook` is told when an API it
lists in `messages()` is done, on the management node that published the event, for a success and for a failure
(`evt.isSuccess()`); no extension declaration is needed, the plugin's beans are read when it loads. `messages()` is
read once, then: it names exactly the classes the hook is told of (a subclass of a listed class is not), and a hook
that throws there, returns null or lists a sync call API (`APISyncCallMessage`, answered by a reply, not an event)
fails the load, naming the plugin and the hook. `done(msg, evt)` gets the API message its service handled and the
event the platform publishes: both are the platform's own objects, shared with the publish and with the hooks of
other plugins, and a hook must not change them. The call comes after the platform decided the outcome; the platform
does not wait for a hook, and what a hook throws is logged with its class and the plugin's id and does not fail the
API. The calls of one hook run one at a time, on a thread of the platform, in the order the node saw the outcomes; a
hook must return quickly (long work is the plugin's own task): a call still running after 60 seconds is logged once,
is not interrupted, and the later calls of that hook wait for it. At most 1,000 calls of a hook wait or run; a
further one is dropped, with one warning naming the plugin, the hook and the API each time the bound is reached. A
call still waiting when its plugin is unloaded or upgraded is skipped; a call still running then holds only its own
queue, the next load of the plugin gets a queue of its own. A hook enters use before its plugin's services are
registered and its components started, so it can be called before they start; at unload it leaves use before they
are unregistered and stopped, and a call already running may still run while they stop. A hook is not told of an API
refused before it reached its service (by an API interceptor or a parameter check). A node keeps at most 10,000
delivered messages waiting for their events and drops one waiting longer than 24 hours (and the oldest beyond the
bound, with one warning each time the bound is reached): a hook is not told of a dropped message.

### Platform events

A plugin hears the platform's events through `org.zstack.core.cloudbus.EventFacade`: the paths are the constants of
the `*CanonicalEvents` classes (`VmCanonicalEvents.VM_FULL_STATE_CHANGED_PATH`), and the data an event carries is the
class nested beside its path (`VmCanonicalEvents.VmStateChangedData`), both in the contract from 1.2 with the callback
types `EventCallback`, `AutoOffEventCallback`, `EventRunnable` and `AbstractEventFacadeCallback`. `on(path, callback)`
hears the events of every management node, this one included; `onLocal(path, callback)` only those fired on this
node. A callback subscribed while the node runs is called from the next event on, and `off(callback)` takes it off
(an event already being handed out may still reach it once). A plugin subscribes when it starts and must call `off`
for each of its callbacks in its `stop()`: the platform does not take a plugin's callbacks off at unload, and one left
subscribed keeps the plugin's classes loaded and is still called after the unload. Each call runs on a thread of the
platform's pool, one per event, so calls can overlap; a callback must return quickly (long work is the plugin's own
task).

### Agent command hooks

A plugin's kvmagent part calls `sdk.register_before_command(plugin_id, uri, fn, timeout=30)` to run `fn(cmd)` before
the agent's handler of a command, and `sdk.register_after_command(plugin_id, uri, fn, timeout=30)` to run
`fn(cmd, rsp)` after it; `cmd` and `rsp` are copies of the command's body and the handler's reply (None when not
JSON). A hook is matched by `uri` exactly as the agent registered its handler. Hooks of one uri run in the order
they were registered, each in a thread of its own for at most `timeout` seconds (default 30, 1 to 300; another value
is refused when registering). A before hook that raises, exits or runs past its timeout fails the command with an
error naming the plugin, and the handler does not run; an after hook that does fails the reply, which keeps its
fields with success false and that error. A hook's thread that runs past its timeout cannot be stopped and is left
running. A plugin's hooks go with it when it is unloaded.

Hooks apply to the agent's sync and async commands; a raw uri (`register_raw_uri`) is not hooked. After hooks run
only when the handler replies: a handler that raises fails the command as before, and no after hook runs. A hook
runs outside the handler's own locks: before hooks before the handler takes them, after hooks once it has released
them. At unload the plugin's `stop()` runs first and its uris and hooks are dropped after it, so its hooks can still
run while `stop()` runs.

### VM definition and host facts

A plugin's kvmagent part takes part in a VM's definition with `sdk.register_vm_xml_contributor(plugin_id, fn,
timeout=10)`: `fn(stage, elements, cmd)` runs after each part of a started VM's definition (`stage` is the part's
name, as `cpu`) and once more with `final`, before the user-defined XML hook. `elements['root']` is the root of the
definition being built, a standard-library `xml.etree.ElementTree` element, not an lxml one: calls only lxml has, as
`getparent()` or `xpath()`, are not there. `cmd` is the start command, to be read only; the management node's data
for the plugin is `sdk.get_payload(cmd, plugin_id)` ("Data for the agent part"). Contributors run in the order they
were registered, one at a time, each seeing the changes of the earlier ones. A contributor that raises, exits or runs
past its bound fails the VM's start with `feature plugin <id>: vm_xml:<stage> failed: <cause>` (`did not finish in <n>
s` for the bound); nothing is defined on the host.

`sdk.register_host_fact_provider(plugin_id, fn, timeout=10)` reports `fn()`, a dict, at each connect of the host;
the management node's connect check reads it as `HostConnectContext.pluginFacts(plugin_id)` ("Host connect check"). A
provider that raises, exits, runs past its bound or returns something other than a dict JSON can carry reports
`{"error": "<cause>"}` as its facts, and the connect goes on: what missing facts mean is the plugin's connect check's
decision.

For both, `timeout` is 1 to 60 seconds; another value is refused when registering (`ValueError`). A contributor or
fact provider that runs past its bound cannot be stopped: its thread is left running while the start fails or the
connect goes on without its facts. Contributors run one after another at each stage of a start, and fact providers
one after another at a connect, so slow ones add up (a connect can take as long as the providers' bounds together):
keep the bounds small.

### Libvirt events

A plugin's kvmagent part hears a host's libvirt events with `sdk.register_libvirt_event(plugin_id, event_id, fn,
timeout=10)`: `fn` is called with libvirt's callback arguments for `event_id` on a worker thread that the agent's
libvirt event thread waits for at most `timeout` seconds (1 to 60; another value is refused when registering). A
callback that raises or runs past its bound is logged `feature plugin <id>: libvirt event <id> failed: <cause>`
and the next callback runs. A call past its bound cannot be stopped: its thread is left running, and until it ends
the callback is not called again (each event is logged `feature plugin <id>: libvirt event <id> skipped: an
earlier call has not finished`). So a hung callback holds at most one thread of the agent, not one per event. A
plugin's callbacks go with it when it is unloaded. The agent delivers two events to plugins' callbacks:
`VIR_DOMAIN_EVENT_ID_LIFECYCLE` and `VIR_DOMAIN_EVENT_ID_REBOOT` (`vm_plugin.py` `register_libvirt_callbacks`). A
callback registered for another event id is accepted, with no error or warning, and never called.

### Host connect check

A bean of the plugin that implements `org.zstack.header.plugin.sdk.HostConnectHook` (contract 1.0, bounded from 1.2;
the plugin declares the bean as an extension of that interface in its Spring file) is called at each connect of a KVM
host, after the host's facts are collected: `onConnecting(ctx, completion)` gets the host (`ctx.inventory()`,
`ctx.isNewAdded()`), the plugin's facts from the host (`ctx.pluginFacts(id)`, see "VM definition and host facts") and
the status of its kvmagent part there (`ctx.agentPluginStatus(id)`). The hooks of all plugins run one after another,
in the order of their class names. A hook that fails its completion or throws fails the connect with `feature
plugin[<id>] failed in HostConnectHook: <cause>` (for a throw the exception as its `toString()` reads, as for every
Java hook of the contract), and the hooks after it are not called: a new host is not added, a
host already added stays disconnected. A hook that has not answered after 30 seconds fails the connect the same way,
the cause `did not finish in 30 s`; its later answer is ignored and logged, and until it comes every further connect
fails at once at that hook with the cause `an earlier call has not finished`. A hook is called on a thread of the
platform, at most four calls of one hook at a time (the connects of several hosts); a further call waits for its turn
within its own bound, and one whose bound passes while it waits fails the same way and is not made. The connect runs
in the host's queue, so a hook delays every operation on the host while it runs: answer quickly.

### Data for the agent part

A bean of the plugin that implements `org.zstack.header.plugin.contract.AgentCommandPayload` (contract 1.2; no
extension declaration is needed, the plugin's beans are read when it loads) sends the plugin's data to its kvmagent
part with an agent command of a KVM host. `paths()` names the agent paths the hook adds data to, exactly as the
platform's constants name them (`KVMConstant.KVM_START_VM_PATH`, `/vm/start`); it is read once, at load, and a hook
that throws there or returns null fails the load, naming the plugin and the hook. The commands that carry a plugin's
data are those the management node posts to a KVM host through `KVMHost`'s HTTP call (`KVMHost.Http`, which the VM
start uses; a command posted another way carries no plugin data), and the three secret commands `KVM_GET_SECRET_PATH`,
`KVM_ENSURE_SECRET_PATH` and `KVM_DELETE_SECRET_PATH` (`/host/key/envelope/getSecret`, `ensureSecret`,
`deleteSecret`). Before such a command goes to a listed path, the platform calls `payload(path, hostUuid, command)`:
`hostUuid` is the host the command goes to and `command` a copy of the command's body (each hook gets a copy of its
own; changing it changes nothing). What it returns, made of values JSON can carry, is placed at
`kvmHostAddons.plugins.<plugin id>` of the command, where the agent part reads it with `sdk.get_payload(cmd,
plugin_id)`; null adds nothing. The data of two plugins never meets; two hooks of one plugin on one path have their
maps merged, the later bean's keys winning.

A hook runs on a thread of the platform for at most 5 seconds, counted from the agent call: at most four calls of one
hook run at a time, and a further call waits for its turn within its own bound; one whose bound passes while it waits
fails as below and the hook is not called for it. A hook that throws or does not return within that bound fails the
agent call with `feature plugin[<id>] failed in AgentCommandPayload: <cause>` (the cause `did not finish in 5 s` for
the bound), and so the operation the call belongs to: a VM start fails and is rolled back as for any failed start; for
the three secret commands the message asking for the command is answered with that error. A call past the bound is not
interrupted; its late answer is ignored and logged, and until it ends every further call of that hook fails at once
with the cause `an earlier call has not finished`. So a hook that hangs holds at most four threads of the platform,
whatever the number of commands; a plugin whose hook hangs and is then reloaded holds four threads per load of the
platform's pool until the hung calls end. A hook runs on every call to a path it lists, for every VM and host: keep
it quick,
and send no secret (the data travels in the command's body, which the platform may log as it logs its commands). A
plugin's hooks go with it when it is unloaded; a call that began before still runs, and its data is still sent.

The agent part answers the management node through a path of the plugin's own: a bean of the plugin registers it with
`RESTFacade.registerSyncHttpCallHandler(path, type, handler)` (or `registerSyncHttpStatusBodyCallHandler`), and the
agent posts to the node's command URL (`RESTFacade.getSendCommandUrl()`) with the path in the `commandpath` header. A
path is registered once: a path the platform or another plugin holds is refused (`duplicate SyncHttpCallHandler[...]
for the command path[...]`, or `duplicate SyncHttpStatusBodyCallHandler for path[...]`). When the plugin is unloaded
(an uninstall, or an upgrade before the new version loads), the handlers its class loader defined are removed, so its
next version registers the same path again without a restart of the management nodes; a handler of the plugin
registered through a platform class (a platform adapter wrapping the plugin's callback) is not removed and keeps the
path. The removal comes after the drain of the plugin's running operations, before its components stop. The drain
waits at most 5 seconds, and only for the messages its services are handling at that moment: an agent's call to the
path that arrives during the drain is still served by the plugin's handler, but an operation that has returned from
its handler and waits for its agent's report is not waited for, and a report that arrives after the drain, before the
next version registers the path, is answered 404 (`no handler found for the command path`) and its body is logged at
WARN. A plugin whose operations wait for their agent's reports longer than that can keep itself from being
uninstalled while they run by recording them for its `lifecycle.inUseQueries`, which run at an uninstall (not at an
upgrade's unload); such a query should read the plugin's own tables (the platform requires only one `SELECT`).
A load that fails at any point, while its context is built
included, leaves no handler its class loader defined, so a corrected package registers the same path at once. The
platform's handlers and other
plugins' stay.

`sdk.mask_reply_fields(plugin_id, *paths)` (contract 1.3), called by a handler of the plugin's own path, marks
fields of the reply of the call being handled, async or sync: each path is member names joined by dots (`secret`,
`result.password`, no array indexes). The agent's log line of the reply shows them `*****`, and the reply names them
to the management node in its member `SENSITIVE_FIELDS`, so that the node masks them in its logs too. A value is
masked unless it is null, false, zero, empty text or an empty array or object. Calls in one handler merge: a later
call adds its paths (a path named twice counts once) and nothing marked is unmarked. A call without paths, a path
outside that form, and a path whose first name is `success`, `error` or `SENSITIVE_FIELDS` are refused with
`ValueError`, which fails the call as any raise of the handler. The values are sent unchanged: the plugin's
management node part (`KVMHostAsyncHttpCallReply.getResponse()`, whose map carries `SENSITIVE_FIELDS` as one
more entry, or a typed response read from it, which ignores that member) and its own after command hooks read
them in clear and keep them out of their own logs and answers. The reply must be a JSON object: a reply of
another shape, and the error reply of a handler that raised, are sent without the names, and the management node
logs them in clear; a raw or stream reply is never
marked. If the agent cannot add the names, the reply is sent without them (the management node logs it as any
reply) and the agent logs one WARN naming the plugin, never a value. The mark ends with the call and belongs to the
handler's thread: a mark set from a before or after command hook (they run on threads of their own) or from a thread
the handler starts is lost. The management node masks the named values in the lines of `RESTFacadeImpl` that print
an agent's reply (the TRACE `[http response(...)]` lines of async and sync calls; the WARN of a callback without a
task uuid or whose call is gone, and the body it keeps for the `DumpFailedRestTasks` signal; the WARN of a reply
whose error code fails validation) and in the bus lines of `KVMHostAsyncHttpCallReply` and
`KVMHostSyncHttpCallReply`, written compact with the `SENSITIVE_FIELDS` member kept; a reply without the member is
printed exactly as before, without being read, and so is a body that is not JSON. A member written in the agent's
own expression form (`["obj['imageData']"]`, which the agent's `@log.sensitive_fields` puts into some platform replies
for its own line: the console screenshot's and the host files') is no mark: such a reply is decided on its text,
not read, and printed exactly as before, without a WARN, and its bus line is printed without a copy; the agent
never mixes the two forms in one member (a plugin's mark replaces the member), and in a mixed one the node masks the
paths and skips the expressions. It masks by the member whenever the reply holds one well-formed, so a handler that
names a member of its own `SENSITIVE_FIELDS` without marking has those fields masked too; a member that is not a
list of such paths masks nothing and is logged with one WARN, and a reply whose masking fails is printed as it came
with one WARN; neither names a value. Not covered: the error texts that quote a reply answered with an HTTP error
status (a marked reply is answered 200); a marked reply whose typed parse fails, whose exception text, in a WARN and
in the error's details, can quote a value; the bus lines of the carrier replies of other agents (virtual router,
appliance VMs), while the `RESTFacadeImpl` lines above mask any agent's marked reply; and the plugin's own lines.
An older agent or management node does not mask: both sides need contract 1.3.

### Host candidates

A bean of the plugin that implements `org.zstack.header.plugin.contract.HostCandidateFilter` (contract 1.2; no
extension declaration is needed, the plugin's beans are read when it loads) removes hosts from the candidates when the
platform picks a host for a VM: at a create, a start, a migration, and for the lists of candidate hosts (the
candidates for a new VM, for a migration). It runs after every filter of the platform (its adapter is declared with
the order -10000, below all of them): `refuse(vm, vmOperation, candidateHostUuids)` gets the VM as the allocation sees
it, the operation (`VmInstanceConstant.VmOperation` names: `NewCreate`, `Start`, `Migrate`, ...) and the uuids of the
candidates the platform left, all to be read only, and returns host uuid -> reason for the hosts this VM must not use
(empty or null for none). For a create the VM's record exists, without a host; for the list of candidates for a VM not
yet created, `vm` is a stand-in with the uuid `Platform.FAKE_UUID` carrying the requested offering, image and default
network. The filters of several plugins run one after another in plugin id order, each seeing the candidates the
earlier ones left.

What a filter costs: it must answer in milliseconds from what the plugin already holds, with no call to a host and no
long query. By default (the global config `hostAllocator.concurrent` of category `hostAllocator` is false) a
management node allocates hosts one allocation after another in a single queue, and the allocation waits for the
filter on that queue's thread: a filter's time is added to every VM create, start and migration waiting behind it on
that node, and to the lists of candidate hosts. The bound is 5 seconds per call, counted from the allocation's call;
with the global config `hostAllocator.usePagination` on, the allocation calls the filter once per page of hosts and
the bound applies to each page. A filter that throws or does not return within its bound fails the allocation with
`feature plugin[<id>] failed in HostCandidateFilter: <cause>` (the cause `did not finish in 5 s` for the bound). A
call past the bound is not interrupted; its late answer is ignored and logged, and until it ends every further call of
that filter fails at once with the cause `an earlier call has not finished`: while that lasts, every allocation that
reaches the filter fails. With `hostAllocator.concurrent` on, at most four calls of one filter run at a time and a
further call waits for its turn within its own bound; one whose bound passes while it waits fails the same way and the
filter is not called for it.

A filter that refuses every candidate left fails the allocation with `feature plugin[<id>] failed in
HostCandidateFilter: left no host: <host uuid>: <reason>; ...`, at most five hosts listed and the rest counted (`and
<n> more`). The allocation treats these failures as it treats a platform filter that leaves no host: a VM operation
fails with that error, a list of candidate hosts comes back empty, and with pagination on, the allocation goes on with
the next page of hosts. A plugin's filters go with it when it is unloaded; a call that began before still runs, and
its answer is still used.

### Migration check

A bean of the plugin that implements `org.zstack.header.plugin.contract.VmMigrationCheck` (contract 1.2; no extension
declaration is needed, the plugin's beans are read when it loads) checks a live migration before it starts:
`check(vm, destHostUuid, completion)` is called after the destination host is chosen and before anything moves, with
the VM on its source host (to be read only) and the destination's uuid. `completion.success()` lets the migration go
on; `completion.fail(error)` refuses it with `feature plugin[<id>] failed in VmMigrationCheck: <reason>`, the reason
being the error's details. The checks of several plugins run one after another in plugin id order and stop at the
first refusal. The check runs on both kinds of live migration: the platform's migrate call (`MigrateVm`) and a
migration together with its storage. A refusal, a throw or a bound passed stops either before it starts, as a
migration the platform refuses at that point: nothing has moved (no volume is created on the destination storage),
the destination's reserved CPU and memory are returned, the platform's migrate extensions are told the migration
failed (`failedToMigrateVm`), and the VM keeps running on its source host.

A check is called on a thread of the platform: at most four calls of one check run at a time (the migrations of
several VMs), and a further call waits for its turn within its own bound; one whose bound passes while it waits fails
as below and the check is not called for it. A check that throws or has not answered after 30 seconds refuses the
migration the same way, the cause being the exception as its `toString()` reads (`java.lang.RuntimeException:
<message>`; an `OperationFailureException` gives its error, as a refusal does) or `did not finish in 30 s`. A call
past the bound is not
interrupted; its later answer is ignored and logged, and until it comes every further migration is refused at once at
that check with the cause `an earlier call has not finished`. A plugin's checks go with it when it is unloaded; a call
that began before still runs, and its answer is still used.

### Steps in VM operations

A bean of the plugin that implements `org.zstack.header.plugin.contract.VmOperationStep` (contract 1.2; no extension
declaration is needed, the plugin's beans are read when it loads) adds a step to the VM operations it lists in
`operations()`: `NewCreate` (the first start of a new VM) and `Start`. The step runs after the VM runs on its host and
before the operation reports success (before a start records the VM Running, before a create records it Running or
Paused); the operation waits for it, and so does the create or start API. A create asked to leave the VM stopped
(strategy `CreateStopped`) defines the VM paused on its host, so its guest does not run while the step runs; the step
runs, the create records the VM Paused and then stops it. A create that only records the VM (`JustCreate`) starts
nothing and runs no step; the VM's first start then takes the create's path and runs the `NewCreate` step, not a `Start`
step. `run(vm, operation, destHostUuid, completion)` gets a copy of the VM as the operation sees it, its host set to the
destination (`vm.getHostUuid()` is `destHostUuid`), to be read only, the operation's name and the host the VM runs on.
It does not get the operation's specification, data or flow chain: a step cannot change the operation's resources, only
succeed, fail, or do its own work. A step is for work the operation must wait for; work that need not hold the operation
up listens to the VM state event ("Platform events"). Steps of several plugins run one after another in plugin id order.

`operations()` and `timeoutSeconds()` are read once, when the plugin loads: a step that throws there, returns null,
lists no operation or another one, or declares a bound outside 1 to 1800 seconds fails the load, naming the plugin and
the step. The bound (default 300 seconds) applies to `run` and to `rollback`. A step that fails its completion, throws
or has not answered within its bound fails the operation with `feature plugin[<id>] failed in VmOperationStep: <cause>`
(the cause `did not finish in <n> s` for the bound; for a throw the exception as its `toString()` reads, in a
rollback's log line too). The operation then rolls back as for a failure of its own steps:
the steps already run are rolled back, the last first, this step's `rollback(vm, operation, destHostUuid, completion)`
among them, and a start puts the VM back in its former state, a create fails as any failed create does. `rollback` is
also called when the operation fails at a later step, and after a `run` that failed or ran past its bound; it is not
called for a step that was skipped, nor for a call whose bound passed while it waited for its turn (that call was never
run). A rollback that throws or runs past its bound is logged and the operation's rollback goes on. A step and its
rollback each run on a thread of the platform: at most four calls of one step run at a time (the operations of several
VMs), and a further call waits for its turn within its own bound; one whose bound passes while it waits fails as above
and the step is not called for it. A call past the bound is not interrupted; its later answer is ignored and logged, and
until it comes every further operation fails at once at that step with the cause `an earlier call has not finished` (the
rollbacks are counted apart from the runs).

An operation keeps the steps it took when it was built. A step whose plugin was unloaded or upgraded before the step
began is skipped, with a log line; a step already running ends or reaches its bound, and its rollback is still called
if the operation fails later. The uninstall does not wait for it. Steps apply to every VM whose create or start runs
the platform's own operation: every user VM; an appliance VM (a virtual router) gets them on its starts but not at its
creation, which takes a path of its own; on a start of another kind of instance that runs the platform's added steps
(a bare metal instance), `destHostUuid` can be null.

For the steps the create path now calls the platform's added flows (`VmOperationAdditionalFlowExtensionPoint`) as the
start path does; the platform's own implementations add none to a create.

There is no step before the operation's own steps on the management node. Work that must happen before a VM starts
uses the contract's existing ways: an API interceptor refuses the call (`ApiMessageInterceptor`); the agent part's
before hook on the start command (`sdk.register_before_command`, "Agent command hooks") fails the start before the VM
is defined; the data for the agent part (`AgentCommandPayload`, "Data for the agent part") and the agent's VM
definition contribution (`sdk.register_vm_xml_contributor`, "VM definition and host facts") fail the start; and the
host candidate filter (`HostCandidateFilter`, "Host candidates") keeps the VM off hosts it must not use.

### Per-resource settings

A static `GlobalConfig` field of a plugin class annotated `@BindResourceConfig({VmInstanceVO.class, ...})`, its
config declared in the plugin's `classes/globalConfig/*.xml` in the category of its id, is bound when the plugin
loads: the resource config APIs list and set it per resource and `ResourceConfigFacade.getResourceConfigValue(gc,
uuid, cls)` reads it, as for a platform config. A plugin's `@BindResourceConfig` applies to the configs it declares
itself: a field on any other config (a platform config too), a field whose config is bound already, or one that is
not a static global config fails the load, naming the plugin. When the plugin is unloaded the
binding goes, with its event callbacks: the APIs then refuse its identity as any unknown one. The values set per
resource stay in `ResourceConfigVO` while the plugin is installed and are used when it loads again; an uninstall
removes them (below). Only the admin sets the per-resource value of a config a plugin loaded at runtime declares
(every contract plugin; a plugin taking effect with a restart has its configs bound as the platform's, under the
platform's rule), and only through the resource config APIs: they refuse an update, a batch update or a delete of such
a setting unless the session is the admin account's (`ORG_ZSTACK_RESOURCECONFIG_10010`, "the resource
config[category:..., name:...] belongs to a feature plugin, only the admin can set or delete its value"), and a batch
holding one such setting is refused as a whole. Such a setting has no system tag form: the tag
`resourceConfig::<category>::<name>::<value>` naming it is refused with the same error, for the admin too, where an
API's system tags are checked (the top-level `systemTags` of a create API; the tag APIs refuse every resource config
tag, as before), and is ignored, with a warning in the management node log, wherever else it reaches the platform (a
tag field that is not checked, an inner message): the operation goes on and the value is not set. Reading the values
keeps the platform's rule (an account reads them on the resources it may access); writing the platform's own settings,
by the APIs or by the tag, is as before: the resource's owner may set them.

### System tags on existing operations

A plugin class annotated `@TagDefinition` declares system tags as the platform's do: static `SystemTag` or
`PatternedSystemTag` fields with a format and a resource class (`new PatternedSystemTag("tpm::option::{value}",
VmInstanceVO.class)`), `@AdminOnlyTag` on a field for a tag only an admin may give. Only the fields the plugin's own
classes declare count (not those inherited from a platform class). They are registered when the plugin loads (the
field then holds the registered tag) and removed when it is unloaded. A plugin's tag is its own: its format begins
with a literal token (not a `{...}` placeholder), and it matches no tag already registered, the platform's or
another plugin's, nor does any of them match it. Every tag is checked before any is registered: a field holding
null, a tag without a format or resource class, or one that breaks these rules fails the load, naming the plugin and
the field (and the tag it collides with), and nothing of the plugin is registered. While the plugin is loaded, an
API call that creates a resource accepts its tags as the platform's own (it refuses a tag that no loaded definition
matches, and an admin-only tag from an account that is not an admin); after the unload it refuses them again. The
platform checks no system tags of calls that do not create a resource: on such a call (a resize, an update) the
plugin checks its own option, its value and who may give it, in a `GlobalApiMessageInterceptor` of its own. Tags
given stay in `SystemTagVO` with their resources after an uninstall, unless the plugin's `lifecycle.cleanup` deletes
them.

A tag carrying a secret is marked `@SensitiveTag(tokens = {"<token>"})` (`org.zstack.tag.SensitiveTag`, contract
1.3) on its `PatternedSystemTag` field. While the plugin is loaded, the values of those tokens are printed `*****`
(`probeSecret::*****`) wherever the management node prints or records the `systemTags` or `userTags` of a message:
the bus log and its WARN dumps (the one of a call from another node included), the REST server's log of the request
(the top-level `systemTags` and `userTags` of the body; the rest of the body as before), the request of the audit
record, and the REST server's store of asynchronous API calls, which keeps the log's form ("Secrets" 2). The
annotation alone: its default output, the named tokens replaced; a `customizeOutput` of the plugin's own is refused.
If masking a tag fails, the tag is printed as given and the management node log says so at WARN, naming the message
class. After the unload the plugin's tags are printed as given again. The platform's own sensitive tags are masked
the same way, with or without a plugin, from this platform on: a VM create's `consolePassword::...` is printed
`consolePassword::*****`, and `userdata::...` in its own masked form: the masked user data is base64-encoded
(base64 input stays base64, plain input is encoded), and only
inside the encoded text is the password list of a cloud-init `chpasswd` replaced by `*****:*****` (an operator sees
another base64 text, which decodes to the cloud-config with that list masked); other user data, YAML without that
list or user data that is not YAML (a MIME multipart body, even when a cloud-config part of it holds a `chpasswd`
list, or a script), is printed as given, without a WARN. Before,
they were printed as given there. The tag of the update-tag API (`APIUpdateSystemTagMsg.tag`, PUT
`/system-tags/{uuid}/actions`) is masked as the create-tag APIs' tags are (`@NoLogging(type = Tag)`, with or without
a plugin, from this platform on): its sensitive tokens are `*****` in the bus log, the audit record and the request
store, and the REST server logs that path's request body as `*****`, as it logs the create-tag paths' bodies. Not
covered: the tag is stored as given in `SystemTagVO` and answered by the tag query APIs, unless the plugin's own
interceptor takes it out of the message; the request log's `Query:` part of a GET (a create call carries its tags in
the body); a message field that carries system tags under another name: `rootVolumeSystemTags`,
`dataVolumeSystemTags`, `dataVolumeSystemTagsOnIndex` and the disks' `systemTags` of `APICreateVmInstanceMsg`, the
`rootVolumeSystemTags` of `APICreateVmInstanceFromVolumeSnapshotMsg` (which also has `dataVolumeSystemTags`),
`APICreateVmInstanceFromVolumeSnapshotGroupMsg`, `APICloneVmInstanceMsg`, `APICreateBareMetal2InstanceMsg` and
`APICreateObservabilityServerMsg`, the items' `systemTags` of `APICreatePriceTableMsg`; and whatever the plugin logs
itself.

### Query APIs of a plugin

A plugin's query API is a platform query over its own entity: an `@Entity` of the plugin (in `mn.entities`), an
inventory class annotated `@Inventory(mappingVOClass = <the entity>.class)`, and an `APIQuery<X>Msg` extending
`APIQueryMessage`, annotated `@AutoQuery(replyClass = ..., inventoryClass = ...)` and `@RestRequest(path = "/<plugin
id>/<things>", method = HttpMethod.GET, responseClass = ...)`, admin only as all its APIs, its reply extending
`APIQueryReply` with `setInventories(List)`. When the plugin loads, the platform adds the query metadata of its
`@Inventory` classes (those of its own class loader), as it does at start for its own; while it is loaded, `GET
/<plugin id>/<things>?q=<field>=<value>&limit=&start=&sort=+<field>&count=` answers as a platform query does, on
every node, `@APINoSee` fields left out. In contract 1.1 a plugin's query stays within the plugin's own inventories,
and its inventories map its own entities: it neither extends nor expands into a platform inventory, and an
`@Inventory` whose `mappingVOClass` is not an entity of the plugin fails the load, naming the plugin, the inventory
and the entity. Every inventory of a plugin has a query API of the plugin, whose permission a ZQL query of the
inventory checks: an inventory that no query API of the plugin answers fails the load. An inventory class of a
plugin is a top-level class with the static `valueOf(<entity>)` and `valueOf(Collection)` the platform's inventories
have, by which a query turns the entities it reads into inventories; a load whose inventory lacks them fails
(`zpkg_tool.py` names the class and the method as `contract-inventory`), and so does a `static` nested one (the
platform leaves out the `@APINoSee` fields of no static class). `@ExpandedQueries`,
`@ExpandedQueryAliases` and `@Queryable` fields are not supported (the contract does not carry them, `zpkg_tool.py`
refuses them as `contract-reference`). An inventory and a query API are the plugin's own: an inventory whose query
name (its simple name without `Inventory`, compared ignoring case) or class name is taken by an inventory already
there, the platform's or another plugin's, or by another of its inventories, whose super class is an inventory not
of the plugin, or whose `@Parent` names an inventory not of the plugin, and a query API whose `@AutoQuery` names an
inventory not of the plugin, fail the load, naming the plugin and both classes; nothing of the plugin is added then.
When the plugin is unloaded, its route goes first, then its metadata, then its permission and hidden field entries
(the platform caches nothing of a plugin's query): the path then answers as an unknown one.

A reason a plugin stores (why a job of it failed, say) is kept as an error, so that each caller reads it in its own
language (contract 1.3): the plugin makes it with a code of its own and format arguments (`Platform.operr(code,
fmt, args)`, the code `ORG_ZSTACK_PLUGIN_<ID>_<n>`), its texts per locale in its
`classes/i18n/globalErrorCodeMapping/global-error-<locale>.<plugin id>.json` (read when the plugin loads), stores the
error's JSON in a column of its entity and reads it back in its inventory's `valueOf` into a field of type
`ErrorCode`. The REST API localizes every `ErrorCode` held by a field of a reply's inventories (an inventory, a list
of them, or an object whose declared fields hold them, by declared type) for the caller's `Accept-Language`, as it
localizes the reply's own error: the error's `message` is in the caller's locale, its `details` keep the text the
plugin wrote; a code without a text in that locale falls back to `en_US`, then to the error's own text. The format
arguments are put into the localized template as the plugin stored them, so an English `details` can appear inside
a Chinese message: pass data (uuids, names, numbers) as arguments, not text meant to be read. A
localization that fails leaves the answer as it is and logs one WARN naming the inventory class. A field may hold
one error, a list or an array of them. A field declared `Object`, a raw collection or a map is not looked into, and
an error that is itself a field of the reply or event (`APIValidateClusterSupportDRSReply.reason`) keeps its text as
before. The class table this walk keeps drops a plugin's classes at its unload, after its calls are drained.

The rule is the same for the platform's own answers, and it changes these: the error held by
`CloneVmInstanceInventory` (`APICloneVmInstanceEvent`), `TrashCleanupResult` (`APICleanUpTrashOnPrimaryStorageEvent`,
`APICleanUpTrashOnBackupStorageEvent`), `DeleteSnapshotGroupResult` (`APIDeleteVolumeSnapshotGroupEvent`),
`RevertSnapshotGroupResult` (`APIRevertVmFromSnapshotGroupEvent`), `BatchDeleteVolumeSnapshotStruct`
(`APIBatchDeleteVolumeSnapshotEvent`), the `Failure` of `APICreateRootVolumeTemplateFromVolumeSnapshotEvent` and of
`APICreateDataVolumeTemplateFromVolumeSnapshotEvent`, `AddHostFromFileResult` (`APIAddHostFromConfigFileEvent`),
`PowerOffHardwareResult` (`APIPowerOffHostEvent`), `AttachTagResult` (`APIAttachTagToResourcesEvent`),
`RefreshPhysicalServerResourceAssignmentResult` (`APIRefreshPhysicalServerResourceAssignmentsFromProfileEvent`) and
`APIBatchRequest.BatchOperationResult` (the AI module's batch events: `APIDeleteDatasetsEvent`,
`APIDeleteModelEvaluationTasksEvent`, `APIDeleteModelServiceInstanceGroupsEvent`, `APIDeleteModelServicesEvent`,
`APIDeleteModelsEvent`, `APIRestartModelServiceGroupsEvent`, `APIUpdateDatasetsEvent`) now has its `message` in the
caller's `Accept-Language`, as the answer's own error has, where it was in the node's default language (`en_US`).
A caller without `Accept-Language` gets the `en_US` text, which an error made by `Platform.operr` already carried; an
error without a code gets its `details` as its `message`. `APIKvmRunShellEvent`'s `ShellResult` errors sit in a map
and keep their text.

### Operation records

A plugin's API message answered by an event (an asynchronous API) that implements `APIAuditor` names the resource
its call's audit record is kept on; fields marked `@APIParam(resourceType = ...)` give a record per resource too.
Both are registered when the plugin is loaded and dropped when it is unloaded. An `APIAuditor` of a plugin's
synchronous API (one answered by a reply) is never called: such calls are not audited, as the platform's own
synchronous APIs are not. What `audit` may answer: a result, the record on that resource (`new Result(null, type)`
keeps the record on resource "" of that type); or null, no record of the auditor for the call (the platform's rule
for an API with an auditor: the call then has only its `@APIParam` resources' records, or none). A throw, a result
whose `resourceUuid` or `resourceType` is null, an `audit` that does not end within 10 seconds, or a call that
could not be run (its plugin unloaded meanwhile): the call gets the records it would have without the auditor (its
`@APIParam` resources' records, or the record without a resource) and the management node logs `feature
plugin[<id>] failed in APIAuditor: <cause>; the audit of <API class> is written without it`. While a call that
passed the 10 seconds has not ended, every next call of that auditor is answered the same way at once. For an API
answered by an event, the platform's audit and the answer to the API's caller are handled one after the other, in
no fixed order, so an auditor that takes up to its bound of 10 seconds can delay the answer to the caller by as
much. An auditor reads its message and event only: it must not wait on anything (no database, no remote call). An
auditor class needs a public no-argument constructor, else the load fails. `APIMultiAuditor` and `APILongJobAuditor`
are not in the contract.

### Secrets

A plugin that keeps a secret a user gives it (a password, a key) keeps it in four ways (the first three from
contract 1.2, the fourth from contract 1.3):

1. In an encrypted column of its own entity, declared as the platform declares its own (`KVMHostVO.password`):
   `@EncryptColumn`, `@Column` and `@Convert(converter = PasswordConverter.class)`
   (`org.zstack.header.core.encrypt.EncryptColumn`, `org.zstack.core.convert.PasswordConverter`). The converter
   follows the global config `enable.password.encrypt` of category `encrypt`: with `LocalEncryption` or
   `SecurityResourceEncryption` it writes the value encrypted with the platform's key and reads it back in clear;
   with `None`, the default, the column holds the value in clear, as the platform's own secrets are then held. A
   plugin asks which holds with `org.zstack.header.plugin.sdk.PlatformEncryptionQuery.storesSecretsEncrypted()`
   (contract 1.3; autowired, the platform's bean `PlatformEncryptionQuery`), which answers whether that setting is
   other than `None` at that moment: the setting can change while the platform runs, so ask each time. Where its
   administrator types a secret, a plugin tells them when the answer is no: the platform does not encrypt stored
   passwords, and the secret is kept in clear in the database. When that
   setting is turned on or off, or the platform's key (`encrypt.algorithm`) changes, the platform converts the values of
   its own columns and then, after them, those of the plugins loaded on the node that runs the conversion: it encrypts
   them, decrypts them, or encrypts them again with the new key. Each column of a plugin is converted in a transaction
   of its own, so that it cannot fail the conversion of the platform's columns: if it fails (its table is missing, a
   value cannot be written), the management node log says so at WARN naming the plugin, the entity and the column, and
   its values keep the form they had (see below). A plugin's columns join the conversions when the plugin loads and
   leave them when it is unloaded; an unload that comes while the plugins' columns are converted waits for that to end.
   A conversion driven from inside a caller's own open transaction (`updateValueInCurrentTransaction` of
   `enable.password.encrypt`; no caller updates that setting this way: premium calls the method for another
   setting, `DEFAULT_KEY_PROVIDER_UUID`) would wait on its own row lock and convert no plugin column; the platform's
   own conversion, run on its own, stands.
   The conversion names the entity and the table by the class's simple name and finds the rows by `uuid`: it takes a
   column declared by the entity class itself (not by a mapped super class), annotated `@Entity` and `@Table` without
   another name, with a `uuid` field; any other encrypted column is left out, with a warning in the management node log
   when the plugin loads. On the platform's resources (`ResourceVO`), `@EncryptColumn` marks the columns over which
   the platform keeps an integrity record (with `SecurityResourceEncryption`, a keyed hash of those columns written
   when the resource is saved and when an update changes them, and checked by its integrity verification; the
   integrity record exists only where the platform's crypto module is present). A
   contract plugin's entity is no resource: it declares `@EncryptColumn` as the contract says and is saved and
   updated with its encrypted column, but without those steps, which are keyed on a resource: the platform keeps
   no integrity record
   of its column and verifies none; the conversions above cover the column all the same. Not converted: the values
   of a plugin that is not loaded on that node when the conversion runs (installed but failed, or not yet loaded
   there), or those of a plugin that loads during the plugins' pass itself (it joins after that pass); a plugin that
   loads while the platform's own columns are being converted is still converted, in the plugins' pass that follows
   it. Not converted either: a value another node writes in the former
   form while the conversion runs, after the conversion passed its row (the platform's own columns are exposed the
   same way). Such a value keeps the form it was written in: one written in clear still reads back in clear after the
   setting is turned on, and stays in clear until it is written again; one written encrypted reads back, without an
   error, as its ciphertext once the setting is turned off or the key has changed.
2. Through a field of its own API only. A secret reaches the plugin in a field named `password` of the plugin's own
   API message, annotated `@NoLogging` (`org.zstack.header.log.NoLogging`), never in a system tag nor an ordinary
   per-resource or global setting, whose values are stored and shown in clear (a setting declared secret is the
   exception, way 4). On the management node such a field is masked
   where the platform prints a message: in the bus log, in the REST server's log of the request (the body of an API
   with a `@NoLogging` field is logged as `*****`; a plugin's API is such a path from its load) and in the request
   of the audit record. It is also masked in the REST server's store of asynchronous API calls (`AsyncRestVO`, which
   keeps the request of every call that is not synchronous: a done call's for `rest/completedApi.expiredPeriod`, default
   10800 s, one that never completes for good): the stored request holds the field as the log shows it, and a value that
   is not a text not at all (if the masking fails, the request is stored as before and the management node log says so);
   it is read back for the call's result and web hook only. A platform without this keeps the whole request there in
   clear, the secret included, for that time; rows stored before the platform had it are not rewritten and go with that
   cleanup. The API never returns the secret, in no reply and no inventory, and the plugin keeps it only as long as the
   work needing it runs, deleting it when that work ends, done or failed: with encryption at rest off by default, this
   and the masking above are what keep a secret from staying in the database (a synchronous API's request is not
   stored). A plugin page sends such a call with
   `useFeaturePluginAction` and the request option `sensitive: true` (`FeaturePluginApiRequest.sensitive`): the
   body is kept out of the call's de-duplication key and of the page's action state (two such calls on one path
   while the first runs: the second is refused as a duplicate), the operation history keeps the call by its name,
   user, status and result with the body's values as `[REDACTED]`, and so does the error record of a failed call.
   Not covered by the option: the browser's network tab, the API Inspector debug mode (off by default; when an
   operator turns it on, every request is shown in clear), the Apollo devtools of a development build, and a page
   built for a newer BFF than the one running (the BFF's refusal of the unknown `sensitive` field echoes the call,
   body included, into the error shown). A field named `password` is also masked by name where the option does not
   reach (the records of the response, a log printing a body).
3. A command a plugin runs inside a guest with a secret in its text: send `GuestToolsExecuteCommandMsg` with
   `secretCommand` instead of `command` (exactly one of them; both or neither fails with
   `ORG_ZSTACK_GUESTTOOLS_10033`). The platform runs it as it runs `command`; its text is in no log of the management
   node or the host (it is masked as `*****`), and the script and the run's output files are deleted from the guest
   after the run. What the platform cannot close: the script exists on the guest's disk while it runs, and deleting a
   file does not overwrite its blocks; logging inside the guest (Windows PowerShell script block logging and
   transcription when the guest's policy enables them, a shell's history if the script starts one, the qemu guest
   agent's own log at a verbose level); what the command prints, which returns to the plugin in clear (below); a
   crash between the upload and the deletion (the next marked command of the VM
   overwrites the same file and deletes it). The platform's own API `APIExecuteGuestVmCommandMsg` is not changed: its
   command text is still in the REST request log and its bus log (ZSTAC-93560). For a secret the guest must keep, or
   that must not be on its disk even for the run, use the key exchange: the guest creates a key pair and returns its
   public key (the private key never leaves the guest), the plugin encrypts the secret on the management node with
   it and sends only the ciphertext, and the guest decrypts it where it is used, then destroys the key.

   The management node's TRACE line of a call to a KVM host's agent (`json POST [<url>], <body>`, logger
   `RESTFacadeImpl`, whose package ships at TRACE in `conf/log4j2.xml`, so the line is written by default) and the
   error text of such a call that times out (`[Async Http Timeout] ... command: <body>`, logged at WARN and carried
   in the error) print the command as sent with the values of its class's `@NoLogging` fields masked as the bus log
   masks each field's type (`*****` for the plain kind, a `Uri` with only its credential part hidden, so the Ceph
   commands' monitor addresses show as sent, a `LongText` as its first and last ten characters, a `Tag` through the
   tag masking): the fields of the class and those of the objects and lists of objects it holds, by their declared
   types; everything else of the text, the plugins' data included, in its order and as sent (compact JSON, as the
   platform sends it). A command whose class has no such field is printed exactly as before, without being read.
   Before this platform, the line was masked only by the logger's mask words: the values of the `@NoLogging` fields
   of the message the thread handles, replaced where they appear verbatim in the line. They kept a one-line value
   carried by that message out of it (a VM start's console password), but not a value whose JSON text differs from
   its raw text (a multi-line script, a value with a quote or a backslash), a value the handled message does not
   carry, a line written on a thread without the words, nor anything in the timeout's text, written on a timer
   thread. The mask words still apply on top. This holds for every command posted through `KVMHost`'s HTTP call, the
   platform's own included; building it costs about 0.1 ms for a VM start's command and a map lookup for a command
   without masked fields. A command whose text cannot be read is printed as sent in the line, with a WARN naming the
   call, and its timeout's text is `[protected request body omitted]`. Not covered: a masked field only a subclass of
   the declared type holds; map values and object arrays, which are not entered; a recursive declared type below its
   first level; commands `KVMHost` posts outside its HTTP call (the secret commands `getSecret`, `ensureSecret`,
   `deleteSecret` and `executeSyncHttpCall`, none with a masked field today); commands posted another way (the SFTP
   backup storage's, the Ceph agents'). A plugin posting its own call keeps its log free of a secret with
   `RESTFacade.asyncJsonPost(url, body, logBody, headers, callback, unit, timeout)` (contract 1.3): `logBody` gives
   the text the TRACE line and a timeout's error print instead of the body; it is called only for them (by default,
   on every call, as the line is written), and one that throws leaves the body in the line and `[protected request
   body omitted]` in the timeout's error.

   A guest command marked secret also keeps its output out of the logs. The agent's reply of such a run names
   `stdout` and `stderr` in `SENSITIVE_FIELDS` and the agent's own line of it shows them `*****`; the management
   node prints them `*****` in every line and kept record of that reply ("Data for the agent part"), and the bus
   lines of `GuestToolsExecuteCommandReply` print `result` as `*****` (the reply's `secret` is true). The output
   returns to the caller in clear (`GuestToolsExecuteCommandReply.getResult()`): the plugin keeps it out of its own
   logs and answers; a plugin's own agent hooks on the path receive it too. On the host the agent masks
   `secretFileContent` (the script's text) in its upload request log, so every upload's DEBUG request line, marked
   or not, is parsed and written again (its spacing and escapes can differ from what was sent), and never puts the
   guest agent call's arguments into an error; a marked run that fails answers the management node `run a secret command
   on vm <uuid> failed:
   <cause>`, naming no output. A plugin's own before or after command hook on the upload path
   (`/vm/guesttools/upload_file`) receives the command, the secret content with it, in clear. The platform API
   `APIExecuteGuestVmCommandMsg` is unchanged (ZSTAC-93560). If the agent cannot add the names to its reply, the
   reply goes out without them, the agent logs one WARN, and the management node logs the reply as any reply. A
   marked command to a host whose recorded agent version is below the one it needs, or not recorded yet (a host not
   yet pinged), is refused with `ORG_ZSTACK_GUESTTOOLS_10034` in every mode, before anything is sent; in a grayscale
   upgrade whose switch was on at the management node's start the platform's own check may answer first
   (`ORG_ZSTACK_CORE_UPGRADE_10000` or `10001`). Reconnecting the host upgrades its agent. The version compared is
   the management node's schema version at the host's last connect, not the agent's build.
4. In a setting it declares secret (contract 1.3): a global or per-resource setting whose `globalConfig` XML marks
   it `<secret>true</secret>`, of type `java.lang.String`, in a hot loaded plugin only (a platform setting, or a
   restart-taking plugin's setting, marked so fails the start, and the packer refuses it), with no default or value
   in the package (which would hold them in clear). The administrator sets the value; the declaring plugin reads it
   in clear through the settings interface. So can any plugin's code in the same management node: through the
   contract's `ResourceConfigFacade` (`getResourceConfig(identity)` gives any per-resource setting, whose getter reads
   the clear value), through the platform's own `GlobalConfigFacade`, which is not in the contract but answers any
   global setting by identity to code that looks its bean up, or by SQL on `PluginSecretConfigVO`: the
   mark keeps the value out of the platform's answers, events and logs, not away from code that runs in the node. The
   value is kept in the platform table `PluginSecretConfigVO`, apart
   from the platform's own setting rows and through the platform's password converter, so it is encrypted when the
   platform encrypts stored passwords (`enable.password.encrypt`) and, with encryption off (the default), is in
   clear in that table and so in every database dump (`dump_mysql`, the upgrade's backup, `collect_log`), exactly as
   the platform's own secrets are then; a secret value is never passed through system-property substitution, so a
   `${` in it is kept as typed. The `GlobalConfigVO`/`ResourceConfigVO` row holds only the mark `*****` when a value
   is set and the empty string when not; a row holding the mark with no value in `PluginSecretConfigVO` (left by a
   removal that kept the platform's row) is not set: at the plugin's load the row goes back to the empty string, the
   global one and each per-resource one, and the plugin reads the empty string, never `*****`. An empty value for a
   resource is a delete of that resource's value (by every update path): its row and store row go, and the resource
   inherits again, its parent's or the global value. The mark
   submitted as a value is refused, by the setting's name: it is what the setting answers, not a value.
   `GlobalConfig.updateValueInCurrentTransaction` treats a secret setting as the update API does (the mark in the
   row, the value in the store, no substitution), in the caller's transaction. Until the plugin that declares a
   setting is loaded (between the node's start and the plugin's load, or for good when its load fails), the node
   cannot tell whether the setting is secret: a setting whose category is the id of an installed plugin that is not
   loaded takes no write (update, per-resource update or delete), the API answering that the plugin is not loaded,
   and a reset of all settings skips it and says so in its log; reads are unchanged. What the store holds decides
   too: a setting
   with a value in `PluginSecretConfigVO` that no loaded definition declares secret (its plugin installed but not
   loaded, uninstalled with its data kept, or a loaded version that no longer declares it) takes no value through the
   global update, the per-resource update, the batch update or `updateValueInCurrentTransaction`, the refusal naming
   the setting and the way out. For such a setting a write that only removes is always allowed and shows no value:
   an empty global value empties the row and removes the global store row, and a delete of a per-resource value
   removes its row and its store row. A reset of all settings leaves such a setting entirely alone. After a plugin
   is unloaded, or its load is refused, its settings stay known to every node as settings without a definition, as
   after a start, so these answers and the removing writes work at once, with no restart. A plugin version that
   declares secret a setting which
   holds an ordinary value (a value in its global row or in a per-resource row that is neither empty nor `*****`,
   with no value in the store) fails to load, naming the setting, and writes nothing: its value would stay in clear
   in the rows. An empty value or `*****` (an ordinary value that was literally the mark is taken as not set) is no
   obstacle. The two ways on: empty its global value and each per-resource value (an empty value or a delete) before
   the upgrade and set them again after it; or, as the plugin's author, declare a new secret setting and move the
   value in the plugin's own start code through the settings interface. The refusals' texts name these steps. When
   the former, ordinary version's validator refuses an empty value, the first way is closed and only the author's
   route remains.
   A version that declares ordinary a setting that holds secret values fails to load too, naming the
   setting (its values would become clear). Either refusal fails the upgrade, which goes back to the former version
   on rows and a store that were never touched. What the administrator does in each case: a setting newly declared
   secret holds an ordinary value — with the former version loaded, empty that value, upgrade, set it again; a
   setting newly declared ordinary holds secret values — with the former version loaded, empty its global value and
   delete each per-resource value, then upgrade; a plugin installed but not loaded (its load failed) — its secret
   values can only be removed (empty value, delete) until a version loads; a plugin uninstalled with its data kept —
   remove its secret values the same way, or install a version that declares them secret again; an ordinary value
   that reached a secret setting's row outside the APIs (a restore of an older database dump) — the plugin is refused
   at every start and, not loaded, the setting takes no write: uninstall the plugin keeping its data, empty the
   value, install the plugin again. Once a plugin's data is removed, its settings leave the node's memory as soon as
   a reset of all settings, the options API or an update meets them.
   Every API that reads a setting answers a secret setting's value as `*****`,
   never in clear (the global query and ZQL, the resource get, the update and reset answers and their inventories; a
   resource that falls back to the global value is answered the mark, or the empty string when none is set); the
   canonical update and delete events, on the bus and the web hooks, carry `*****`, so a second management node
   re-reads the clear value from the store and never trusts the event. A global secret setting written through two
   management nodes at the same moment ends with every node serving the value the store holds. Resetting all global
   settings clears a secret setting (its stored value is removed and its row returns to empty). A value a secret
   setting's validator refuses is reported by the config's name, not by the value, so neither the API error nor the
   WARN that logs it holds the secret. The value pattern a hot loaded plugin's XML declares for a setting, secret or
   ordinary (`<validatorRegularExpression>`), checks every value written to it, global or per resource, as a platform
   setting's pattern does; a default, or a global value stored by an earlier version, that does not match fails the
   plugin's load, naming the setting, while a per-resource value stored earlier is checked at its next write (a
   pattern in the platform's own `globalConfig` XML, or in a plugin taking effect with a restart, stays unapplied, as
   before).
   The three settings-update APIs print a secret setting's value `*****` in their request-log bodies, in the
   bus and WARN dumps of their messages and the stored request that follows, and in the configs' own update log
   lines; the legacy `POST /zstack/api` prints a body it logs on a failure (and answers it) through the same
   maskers. They print `*****` too for a setting no loaded definition declares (its plugin not loaded or uninstalled,
   or the setting dropped) and for one that does not exist: the value, refused there, may be the secret meant for
   it. A defined ordinary setting's value is logged unchanged. A value written to an orphan ordinary setting (its
   plugin uninstalled, nothing in the store) is masked in the request logs but kept in clear in its row, its update
   log line and its event, as an ordinary setting's value is. `APIGetGlobalConfigOptions` and
   `APIGetResourceBindableConfig` add a `secret` field (`true` for a setting declared secret, absent otherwise): a
   plugin's own page uses it (or the mark in the read value) to show the setting as set ("已设置") or not set
   ("未设置") and to offer a password input that starts empty and never shows the stored value, refusing an empty
   submit; it writes a per-resource secret setting through the page channel with `sensitive: true` (see way 2). The
   platform ships that page part for a per-resource secret setting as `FeaturePluginSecretSetting`
   (`@zstack/design-biz-cloud`, `feature-plugin/secret-setting.tsx`); not covered there, as for every password
   field: the value as the administrator types it in the browser (its memory and the network tab). It shows "set"
   when a value is in effect for the resource, its own or one it inherits (the global value), it offers no way to
   clear a value (clearing is the per-resource delete, through the API), and its `category` must equal the plugin's
   id. A plugin's
   global secret setting has no UI write path through the page channel: it is set on the management node. Not
   covered: a plugin's own error or page that echoes the value its administrator just typed; zstack-cli's command
   history (`~/.zstack/cli/command_history`), which keeps each command as typed and strips only `password=`
   parameters, so a secret is set from the plugin's page or through the API, not typed into zstack-cli; the
   uninstall's backup files (the `feature-plugins` folder beside `dump_mysql`'s backups), which hold the store's
   rows as stored (in clear while the platform does not encrypt stored passwords), mode 600, and which the platform
   never deletes; the legacy `POST /zstack/api` controller, which logs and answers a failed request's body with the
   platform's `@NoLogging` fields (passwords) in clear, as it did before this branch: this branch masks a secret
   setting's value there and nothing else. An uninstall removes
   the plugin's `PluginSecretConfigVO` rows with its other data (below).

### Page slots

A UI part puts its remote modules into platform pages by `ui/slots.json`: entries `{slot, resource, module,
title}`, `title` a message id of its locale files. A page renders the module in a place of its own, inside an error
boundary: a module that fails to load or throws breaks only its own tab, cell, item or field, which shows the
load-failed text. The platform's slots (a module package adds those its module declares, below):

| slot | resource | page | the module gets | what the page does |
| --- | --- | --- | --- | --- |
| `detail.tab` | `Host`, `VmInstance`, `IAM2Project` | the resource's detail page | `{resourceUuid, resource}` | adds one tab per slot, labelled `title` |
| `list.column` | `SecurityGroupRule` | security group detail, the rules tabs | `{resourceUuid, resource}` (the row) | appends one column per slot, headed `title` |
| `detail.field` | `VmInstance` | VM detail, basic information | `{resourceUuid, resource}` | appends one item per slot, labelled `title` |
| `detail.field` | `Cluster` | cluster detail, basic information (KVM, xdragon and other clusters) | `{resourceUuid, resource}` | the same |
| `form.field` | `ResizeRootVolume` | a VM's root volume resize dialog; the volume list's resize dialog on a root volume | `{resourceUuids, resources, onChange(systemTags)}` | renders the field under the size field; adds the tags it reports to the `systemTags` of every call |
| `form.field` | `ResizeDataVolume` | the volume list's resize dialog on a data volume; the block volume expand dialog | the same | the same |
| `form.field` | `CreateVmInstance` | the create-VM wizard, its standard tab, at the end of the base configuration step | `{resourceUuids: [], resources: [], values: {imageUuid, platform, count}, onChange(systemTags)}` | renders the field after the step's own fields; adds the tags it reports to the `systemTags` of the create call |

A `list.column` is appended after the list's own columns and is always shown: in contract 1.1 it is not part of the
user's column chooser nor of an export of the list. A cell's module gets its own row only, not the page nor the
other rows. A `detail.field` appears where the page's layout places plugin fields: on the VM page and on the
cluster page (each of its three layouts) at the end of the basic information; with no plugin field the page shows
nothing there. A `detail.field` module may render its own buttons and dialogs inside its item (there is no slot for
a page action); it stays mounted while the page refreshes its detail. A `form.field`'s resource is the operation the
dialog calls, so one plugin field serves every dialog of that operation that offers the slot (those in the table);
an operation started elsewhere carries no plugin option. In a resize `form.field`, `resourceUuids` are the uuids of
the volumes being resized, and `resources` the rows the dialog was opened on: the VMs in a VM's dialog, the volumes
or block volumes in the others; read `resourceUuids`. A `form.field` brings its own label: its `title` is not shown
(it heads a `list.column` and labels a `detail.field` or a `detail.tab`), the module renders the label with the
field. The field calls `onChange` with the system tags it wants on the calls (a field that never reports adds none,
and with no plugin field a resize dialog sends no `systemTags`); the platform does not check system tags on the
resize calls, the plugin checks its own (see "System tags on existing operations"). A field's tags are dropped when
it leaves the page (its dialog closed, the wizard left, or the field replaced by its error boundary), so a field
reports when it appears and at every change, not only on a change; reporting the same tags again is ignored, so a
field may report at every render.

On `CreateVmInstance` the field gets empty `resourceUuids` and `resources` (the VM does not exist yet) and `values`,
which follow the wizard's form as the user changes it: `imageUuid` and `platform` of the image chosen (absent until
one is), and `count`, the number of VMs to create. The tags it reports are added after the platform's own
`systemTags` of the create call, once for the whole call: a count of three creates three VMs with the same tags.
The confirmation step does not show them. The field's own input is not in the wizard's cached step data, so after
a reload of the page the field is rendered fresh and reports again, and a value the user typed into it (a
password) is gone. Only the wizard's standard tab offers the slot: the fast-create and OVF
import tabs do not, and a create from them carries no plugin tag. A create call's system tags are checked by the
platform against the loaded tag definitions (see "System tags on existing operations").
`zpkg_tool.py` (`ui-slot`) and zstack-ctl refuse another slot kind or resource.

A `form.field` module also gets `onSubmitted(listener)` (contract 1.3). A field calls it to register one listener;
a later call replaces it. When the page starts its operation it takes the listeners of the fields on the page, and
each submit ends with exactly one call of each with `{systemTags, total, succeeded, failed, error?}`: the tags
this field reported, as sent, and the operation's count of resources, of successes, of failures (failed and
exception) and the first error text, as the platform shows it. Two submits end without the operation running: when
the call is refused before it is sent (the page server refuses it, the session has expired, the network fails),
the listener hears `succeeded 0`, `failed` = `total` and `error` the text of the platform's failure message; when
the page skips it because the same operation on the same resource is still running, it hears `succeeded 0`,
`failed` = `total` and `error` exactly `skipped: the same operation is still running` (the earlier submit tells
its own listeners when it finishes). The listener runs after the dialog has closed or the create wizard has left
the page: it must not set the field's React state, because the field may be gone. It may call the plugin's API,
with the function of `useFeaturePluginRead` or `useFeaturePluginAction` the field took while it was mounted, or
keep module state. A listener that needs to know which of its own records a failure concerns asks its plugin's
API; it never parses `error`. `error` carries the failure's text when the page records it; on a shell that never
records it (the portal's), or for an error the page cannot read, the listener still hears the failure, once,
after 5 s, without `error`. A throwing listener is logged in the browser console; the platform's own result
display is unchanged. The resize data volume, resize root volume and expand block volume dialogs and the create VM
wizard (standard tab) call the listeners; a field that never registers gets nothing.

### Plugin pages call the management node

A plugin page calls the management node's REST API with `useFeaturePluginQuery` (GET) and `useFeaturePluginAction`
(POST, PUT, DELETE, shown in the operation history) of `@zstack/design-biz-cloud`, on the session of the user. Each
call names a plugin id, which must be that of a loaded plugin, and the path is checked against that id: a page reads
any GET path, and writes only the APIs under `/<id>/` and, from contract 1.1, the per-resource settings of category
`<id>`, in exactly two forms: `PUT /resource-configurations/<id>/<name>/<resourceUuid>/actions` (body
`{updateResourceConfig: {value}}`) and `DELETE /resource-configurations/<id>/<name>/<resourceUuid>` (back to the
default). Any other write is refused before it reaches the management node ("feature plugin <id> can only change
APIs under /<id>/"), and so are these two on a 1.0 platform. A path is plain segments of letters, digits and `._~-`.
The check keeps a page to its own paths by the id it passes; it is not a sandbox: the management node checks the
session's permissions as for any call, and refuses these two writes unless the session is the admin's (see
"Per-resource settings"). A known limit: the category is compared with the id only, so a plugin whose id equals a
platform config category could write that category's per-resource settings this way.

A call marked as a read carries the request header `X-Read-Only: true` (contract 1.3). The management node then runs
it only if its API is a synchronous one (`APISyncCallMessage`): any other API is refused with HTTP 400 and the error
`ORG_ZSTACK_REST_10000` ("the API <name> is not a read: only a synchronous API is called as a read", in the caller's
language) before the call's API runs: the rate limiter, the request log line, the plugin-upgrade gate, the route
lookup, the body parse, the source-address check and the check of the HTTP method all run first, then the refusal
comes before the session check, the message, the job and any record (so a caller without a session that sends the
header to an asynchronous API gets the refusal, 400, not 401). The header is read by its first value, so a repeated
`X-Read-Only: true,true` marks no read. A call without the header is handled as before. A plugin API is a read
when it is an `APISyncCallMessage` that changes nothing: the platform answers such a call at once, keeps it in no
store of asynchronous calls and the audit does not
record it (it records the APIs answered by an event); the header checks the kind of the API, not what its handler
does, so a synchronous API of the plugin that writes would still run. A read that needs the host's agent is a
synchronous API whose handler waits for the agent's answer (the REST thread waits, up to the API's timeout), or a
GET API answered by an event (`APIGetBlockDevicesMsg` is the platform's example), whose parameters fit a query
string (values, lists, `k.v` maps), called without the header.

`useFeaturePluginRead()` (contract 1.3) returns a function `read(request)` that reads without leaving an operation
record or a toast, never answered from a cache. `read({pluginId, method: "GET", path, params?})` reads any REST
path of the management node, as `useFeaturePluginQuery` does, with `params` as the query string.
`read({pluginId, method: "PUT" | "POST", path, body?})` calls the plugin's own read API (an `APISyncCallMessage`,
path under `/<pluginId>/`) with a body; the management node refuses an API that is not synchronous before it runs
(`X-Read-Only: true`; a GET carries no such header). Either form resolves with the API's answer and rejects with
a `FeaturePluginApiError` (below). A body with GET, or params with PUT or POST, is a type error; another method is
refused. Unlike
`useFeaturePluginQuery`, the function may be called after the component that took it has left the page.

A read (`useFeaturePluginRead`, `useFeaturePluginQuery`) or a call (`useFeaturePluginAction`) that fails rejects
with `FeaturePluginApiError` (`@zstack/design-biz-cloud`): `message`, the text for showing, in the caller's
language; `code`, the management node's global error code (else the error's code); `args`, the text's arguments;
`causes`, for a list refusal, each with its `code`, `message` and `args`, one level deep. A refusal of the channel
itself carries the page server's own code (such as `INTERNAL_SERVER_ERROR`) and no causes; a network failure, or a
call's operation that failed without a management node's error, carries no `code`. A page decides by `code`,
`causes[].code` and `args`, and treats a failure without a code as an unknown one, never by the text, which changes
with the console's language.

### Licensed platform capabilities

Some platform capabilities need an enterprise license, and the platform checks that in its API layer only: a plugin
reaching the capability through the platform's internal messages is not checked. The one known case: running a
command or script in a guest, or uploading a file to it, through the guest tools service (the APIs check the
license; the internal guest command message does not). A plugin that uses such a capability asks first and does not
use it when the answer is no: `org.zstack.header.plugin.sdk.PlatformLicenseQuery.isEnterprise()`, contract 1.1,
answers whether the platform's license is an enterprise license at that moment; the answer can change while the
platform runs, so ask each time. Nothing else of the license is given to a plugin (`LicenseManager` is not in the
contract). A plugin gets it by autowiring the interface (`@Autowired PlatformLicenseQuery`): the platform's license
module provides the bean `PlatformLicenseQuery`. A platform without that module has none, and a plugin autowiring it
then fails to load unless it declares the field optional (`@Autowired(required = false)`).

### Plugins building on a module package

A plugin may hook into what a module package adds to its module (an extension point, a page slot) before the
platform ships it. It requires the module package like a plugin, with the lowest version that has the hook:

```
requires:
  plugins:
    - {id: compute-module, version: ">=5.5.48.157.1"}
```

Ids ending with `-module` are module packages'; their versions compare by every part (`5.5.48.157.1` is lower than
`5.5.48.157.4`), a plugin's by the first three. Build and check the plugin with each such package: `--module-package
<zpkg>` (once for each). Its jars stand in for the platform's in the check, and the page slots it declares
(`provides.uiSlots`) add to the platform's own ("Page slots"). A package given must be one the plugin requires at a
version it accepts (`module-package-not-required`) and bound to the checked builds
(`module-package-build-mismatch`). zstack-ctl installs the plugin only while the module package is installed at that
version, restores the module package only after the plugin is uninstalled, and does not lay the plugin into the war
when the module package is not laid.

A SUG that changes what a released module does is delivered this way: a hook version of the module (an
extension point or a page slot, nothing else changes) and the SUG itself as a plugin requiring it, installed,
upgraded and uninstalled on its own. A plugin's `lifecycle.inUseQueries` and `lifecycle.cleanup` work as a module
package's (see Module packages); the cleanup runs when the plugin is uninstalled, not when it is upgraded or
skipped. The hook versions so far (`5.5.48.157.1`):

| module package | hooks | changes with no plugin |
| --- | --- | --- |
| compute-module | `VmNicCleanTrafficIpExtensionPoint` (plugin/kvm); page slot `detail.tab` of `VmInstance` | kvmagent puts every IPv4 of a NIC into clean traffic, not only the first |
| iam2-module | page slot `detail.tab` of `IAM2Project` | none |
| zwatch-module | `EventFamily.Event` owner account; `NamespaceEventExtensionPoint` adds plugin events to existing namespaces | none |

## Uninstall, upgrade and the plugin's data

- Uninstalling a hot loaded (`H`) plugin deletes its data: the tables its schema files (`db/*.sql`) create, its
  schema history table `plugin_<id>_schema_version`, the values in `GlobalConfigVO` of the global configs its
  `classes/globalConfig/*.xml` declare in the category of its id and their per-resource values (`ResourceConfigVO`
  rows of the same configs), the values of the settings it declares secret (`PluginSecretConfigVO` rows of the
  category of its id), and the API timeouts the platform generated for its messages (`apiTimeout` rows named
  after the classes its `classes/serviceConfig/*.xml` declare and its own `lib/` jars hold). A table of the platform
  or of another installed plugin, a config the platform's own `globalConfig/*.xml` declares, and the timeout of a
  class the war holds or another installed plugin declares are never dumped, dropped or deleted, whatever a package
  names. Values of configs declared only in Java stay, and so do the `configurableTimeout` rows of messages that are
  not API messages and the `apiTimeout` rows of API classes the serviceConfig does not list. The License page's
  confirmation and `zstack-ctl plugin uninstall <id>` say so first (at a terminal zstack-ctl asks yes or no). While
  the plugin is installed, a management node that starts keeps an API timeout an admin changed for one of its
  messages, and the plugin's load takes that value over. While any plugin is installed, a starting node keeps every
  timeout row of a message it does not know that holds a changed value, also one left by an obsolete API or by a
  plugin no longer installed; such rows are cleaned at a start with no plugin installed.
- In this version an `R` plugin (taking effect with a restart) keeps its tables and config values when it is
  uninstalled: only its `lifecycle.cleanup` runs, when its files leave the war; zstack-ctl and the management node
  log say so. A module package's data is the platform's: its uninstall runs its cleanup only.
- The uninstall of a hot loaded plugin checks "in use" (`lifecycle.inUseQueries`) twice: before it asks for
  confirmation, and again after the confirmation and immediately before it backs up the plugin's data. A row the
  plugin made in between refuses the uninstall with the same message, before any backup: nothing is backed up or
  removed, and the plugin stays installed and running. What stays open: a row made between this second check and
  the plugin's unload on every node (the plugin still runs until then) is not in the uninstall's first backup; it
  is in the backup `remove-data` makes of what is left before it deletes it. Closing that too would need the plugin
  to refuse new work before the check.
- Order: the in-use checks (a refusal changes nothing) → a backup (a backup that cannot be written or lacks data
  refuses the uninstall, nothing has changed) → the plugin leaves the desired state and every running management
  node unloads it → then, only when every one of them could, `zstack-ctl plugin remove-data <id> --sha256 <the
  installed package>`: a second backup of exactly what is left, the values of its secret settings (right after that
  verified backup; a failed delete of them stops the removal with nothing deleted, the backup and the removal record
  kept, and running the same command again finishes it), `lifecycle.cleanup`, the tables (the last created first), the
  config values and timeouts, their per-resource values, the schema history table last. Both steps take
  what goes from the same installed package, so the removal never goes beyond what the warning listed and the first
  backup holds, and the uninstall refuses first, changing nothing, in every case the removal would refuse (its
  schema files cannot be read exactly, another installed plugin's package is missing, the schema history does not
  match the package). A node that was stopped does not load the plugin when it starts: it is no longer desired. A
  node that is starting while the plugin is uninstalled may have laid out and loaded it before; it unloads it as
  soon as it is ready (it applies the desired state again then). Until then it can run the plugin against tables
  already gone and its load may create the plugin's config and timeout rows again; an uninstall again (below)
  removes those.
- A hot loaded plugin's `lifecycle.cleanup` statements run in one place only: the data removal (`remove-data`,
  which the uninstall runs once every node has unloaded the plugin), after a backup that holds the rows they
  delete. No other step runs them — not an install, a node's start, `reconcile`, another node's sync, or `uninstall
  --rollback`. Before the statements run, the backup holds, for each statement on a platform table, its rows
  (`mysqldump --no-create-info --insert-ignore --where=<its condition>`) and every row its deletion removes through
  an `ON DELETE CASCADE` key, read from the database then (each child `<key> IN (SELECT <referenced column> FROM
  <parent> WHERE <parent's condition>)`, nested per level); only tables holding such rows are dumped. The removal
  deletes nothing if that backup cannot be written (`cannot back up the data of plugin <id>, nothing is removed:
  <cause>`) or lacks an `INSERT` of each such table (`the backup of plugin <id> is incomplete, nothing is removed:
  <reason>; the unverified backup <path> is kept`), or if a cascade goes deeper than 8 levels (a cycle included) or
  uses a key of more than one column: those two refusals name the statement and the table, and the way out
  (upgrade to a package whose cleanup statements the backup can hold and uninstall it then, or, while the plugin
  is installed, to keep its data, stop every management node, run `zstack-ctl plugin uninstall <id> --rollback`,
  then start them, with `zsha2 stop-node` and `zsha2 start-node` on a zsha2 pair). The uninstall's
  warning names each statement's table with the count of its
  rows and of the rows
  its cascade reaches. Not covered: rows an `ON DELETE SET NULL` or `SET DEFAULT` key changes (they stay, changed,
  out of the backup), a `RESTRICT` or `NO ACTION` key (the statement fails, is logged, and the removal goes on: the
  rows stay), triggers, a non-deterministic condition (`NOW()` and the like, `RAND()`, `UUID()`, a user variable),
  and rows a condition matches that are inserted between the backup and the delete. A package stored before this
  rule whose statements are of another form is refused at its
  removal: upgrade the plugin to a package in the form and uninstall it then, or, while it is installed, to keep
  its data, stop every management node, run `zstack-ctl plugin uninstall <id> --rollback`, then start them.
- When the package of an installed hot loaded plugin is missing from the plugin repository, its tables and config
  values cannot be identified and are kept. If the plugin declares `lifecycle.cleanup` statements (in the installed
  package or the one a node laid out), the uninstall is refused, nothing removed (`plugin <id> is not uninstalled: its
  package <version> sha256 <sha256> is not in the plugin repository, and the package is needed to know what the
  plugin created (the rows its lifecycle.cleanup statements name) and to back it up before it is removed; nothing is
  removed. Add that package to the plugin repository again, then uninstall the plugin again, or, to keep its data,
  stop every management node, run zstack-ctl plugin uninstall <id> --rollback, then start them (zsha2 stop-node
  and zsha2 start-node on a zsha2 pair)`); with the package back the uninstall backs up and removes as usual.
  Without cleanup statements the uninstall goes on, deleting nothing, and checks "in use" again after the
  confirmation. `zstack-ctl plugin uninstall <id> --rollback` (the management node's undo of an install that failed
  to load, and the recovery by hand) keeps all of a hot loaded plugin's data, its rows in platform tables included:
  it runs no cleanup statement, makes no backup and writes no removal record, and says so. The management node's
  undo of a first install then removes what the install created with `remove-data --created`, which backs up first
  and runs the cleanup statements after the backup. Data a rollback by hand keeps is removed, with a backup, as
  the rollback's output says: with the package in the plugin repository, by an uninstall through the platform's
  API (`UninstallFeaturePlugin`, `PUT /zstack/v1/feature-plugins/<id>/actions` with `{"uninstallFeaturePlugin":
  {}}`; the License page lists installed plugins only), offered only when it finds the data (a removal record or
  the plugin's schema history table), or by stopping every management node, running `zstack-ctl plugin
  remove-data <id> --sha256 <sha256>`, then starting them (`zsha2 stop-node` and `zsha2 start-node` on a zsha2
  pair).
- If a management node cannot unload the plugin (it does not answer, its reconcile fails), nothing is removed: the
  plugin is uninstalled and unloaded where it could be, its data and the first backup stay. The uninstall answers
  with an error saying so; uninstalling the plugin again (License page or API; it needs no install) unloads it on
  every running node and removes the data. The same finishes a removal that failed or stopped half way.
- Before the removal, the management node asks every running node, itself included, for its plugin list and what it
  has loaded: if a node still lists the plugin, still has it loaded, or does not answer, nothing is removed and the
  uninstall answers the same error, naming that node. An uninstall again whose first part ran elsewhere (by hand
  on another node) brings the answering node's own records to the desired state first, so that it unloads the
  plugin too.
- Typed by hand (without `--json`), `zstack-ctl plugin remove-data <id>` and, for a hot loaded plugin, `zstack-ctl
  plugin uninstall <id> --rollback` cannot ask the nodes and are refused, with nothing changed (nothing backed up,
  deleted or taken out of the plugin list), while a management node may still run the plugin: this node while it
  runs with the plugin laid out in `<dataDir>/feature-plugins/mn/<id>` (the folder goes once the node has applied
  the uninstall through the platform, or when the node is next started), and every other running node. This node
  is the one whose `management.server.ip` (without one, its default address) the database lists; listed under
  another address, it counts as another node. The refusal names each node and
  the ways out: an uninstall through the platform (it unloads the plugin on every management node, then removes
  its data after a backup), or stopping those management nodes, running the command again and starting them
  (`zsha2 stop-node` and `zsha2 start-node` on a zsha2 pair). For the rollback, the plugin is installed and the
  uninstall is the License page's or the API's; it is offered only when the uninstall's own checks pass (in use,
  the package and data checks, the cleanup's cascade), otherwise the refusal offers only stopping the nodes and
  says that an uninstall is refused now, or that its checks could not be made, and that `zstack-ctl plugin
  uninstall <id>` says why. For `remove-data`, the plugin is no longer installed, so the uninstall is the
  platform's API call (`UninstallFeaturePlugin`, `PUT /zstack/v1/feature-plugins/<id>/actions` with
  `{"uninstallFeaturePlugin": {}}`; the License page lists installed plugins only), offered only when that
  uninstall would find the data (the plugin has a removal record or a schema history table, below); otherwise it
  offers only stopping the nodes and says why. It checks after its lookups, which only read (a plugin with
  nothing known to be left gets that answer), and before any backup or deletion. With `--json` (the management
  node, or a script) neither command makes this check: the caller has, as the management node does above before
  it calls them.
- The uninstall records which package's data is still to be removed: the plugin's id, version and package checksum
  in the table `FeaturePluginRemovalVO`, written as the plugin leaves the desired state with its data to go (not by
  `--rollback`, nor for an `R` plugin or a module package). An uninstall again, or `zstack-ctl plugin remove-data
  <id>` by hand, removes the data of exactly that package, also when the repository holds several versions with
  the same schema files, and also for a plugin without schema files (its config values, timeouts and cleanup
  statements go; an uninstall again through the API also unloads it from nodes that still run its code). The
  record goes with the removal, as its last step, and when the plugin is installed again. If the recorded package
  is no longer in the repository, the rerun is refused naming the plugin, the version and the checksum, and
  nothing is removed: add that package to the repository again (`zstack-ctl plugin add`), then uninstall again.
  zstack-ctl says whether the package of a rerun came from the record or was matched by content.
  `remove-data` by hand with `--sha256` naming another package than the recorded one is refused and removes
  nothing: finish with an uninstall again, or with the recorded checksum.
- Data that no record names is found by content: what a by-hand `uninstall --rollback` kept, and what an undone
  first install kept because its removal did not finish (below). Installing the plugin deletes the record of its
  earlier, unfinished uninstall: if that install is then undone, what the earlier uninstall left stays without a
  record and is found by content too. Such a rerun takes the one package of the plugin
  in the repository whose schema files have, by content, the checksums the schema history records (flyway's CRC32
  of each file) and no other files; packages with the same bytes count once. If none or several that would remove
  different things match, it removes nothing, names the first backup if this node has it, and says to install
  that version again and uninstall it. A limit: once the installed package's bytes have left the repository, a
  never-installed package with byte-identical schema files can be the one match, and its own cleanup statements
  then run. A rerun by content after the uninstall of a plugin whose upgrade had not completed takes the newer
  package's config values, timeouts and cleanup statements; values only the installed version declared may stay.
  A plugin without schema files leaves no schema history, so such data of it (its config values and timeouts) is
  not found: it clears by installing that version again and uninstalling it. The same uninstall again also
  deletes, after a backup, the tables and values an uninstall before this change left, when the package that
  created them is in the repository.
- A rerun, with a record or by content, is refused, naming the package, while another installed plugin's package
  is missing (below). By hand: `zstack-ctl plugin uninstall <id>` backs up, takes the plugin out, records the
  package and prints the ways to remove the data: an uninstall through the platform's API (the call above; the
  License page lists installed plugins only), which unloads the plugin on every node and then removes the data,
  or stopping every management node, running `zstack-ctl plugin remove-data <id> --sha256 <sha256>`, then
  starting them (`zsha2 stop-node` and `zsha2 start-node` on a zsha2 pair). The plugin's code stays loaded on the
  running management nodes until they restart or the next plugin operation through the platform; while another
  management node runs, that remove-data is refused (above), also after a restart; on a single management node
  it runs after that node restarts (its start removes the plugin's folder).
- The tables an uninstall takes are those the plugin's schema history marks: the history must record the installed
  package's schema files as they are (else the uninstall is refused, nothing changed). After an upgrade that ran
  its migrations and was undone (a node could not load the new version), the history records the newer version's
  scripts too: the uninstall then takes the tables of the package whose schema files are the whole history by
  content, lists them in the warning and backs them up with the rest. If that package is not in the repository the
  uninstall is refused, naming the scripts: upload the package of the version whose upgrade did not complete (the
  same bytes), or finish that upgrade, then uninstall the plugin.
- While the plugin's schema history records a migration that failed (flyway 3.2.1 on MySQL keeps what the script did
  so far and records the row with success 0), every uninstall, check, removal and rerun is refused, naming the
  script, and nothing changes; so is every later install or upgrade of the plugin, before any other check, naming the
  failed script and the repair below, as the uninstall's check does. The refusal of the install or upgrade whose
  migration fails names flyway's reason (the script and the database's message) and what may be left: the script's
  row marked failed and whatever the script created before it failed. Repair it by hand first: undo what the failed
  script left (the tables it created), then delete that row from `plugin_<id>_schema_version`, which is what flyway's
  repair does. A first install whose migration fails never becomes desired and has nothing undone: its partial tables
  and the history with the failed row stay until repaired so.
- The backups are files on the management node that carries out the uninstall, under
  `/var/lib/zstack/mysql-backup/feature-plugins/` (mode 600): `<id>-<version>-<time>.sql.gz` before the unload and
  `<id>-<time>.sql.gz` of what the removal deleted, with the tables' structure and rows and the config values, their
  per-resource values and timeouts as `INSERT IGNORE`. The uninstall's API reply (`backupPath`), the License page
  and zstack-ctl name the second (the first when nothing was left to remove); the management node log has it too.
  Backups are never deleted automatically: they accumulate in that folder (`dump_mysql` leaves the subfolder alone).
- Restore by hand while the plugin is not installed, then install the same version again; its migrations find
  the schema history and keep the data:
  `zcat /var/lib/zstack/mysql-backup/feature-plugins/<file>.sql.gz | mysql -u root -p zstack`
  (on a zsha2 pair on either node: the database is shared). The dump drops and recreates the plugin's tables
  (`DROP TABLE IF EXISTS`): restored after a reinstall, it replaces the reinstalled plugin's data. Rows the plugin
  put into platform tables (what `lifecycle.cleanup` deletes) are in the removal's second backup as `INSERT IGNORE`
  rows, with every row their deletes cascade to (`ON DELETE CASCADE`, read from the node's schema), and this
  restore puts them back — meant for after the same package is installed again (each appended dump turns foreign
  key checks off, so the rows go back in any order and existing ones are skipped). A config value is skipped
  by the import when its row exists again or its row id was reused.
- An upgrade keeps tables, schema history and values. A reinstall after an uninstall is a first install: its
  migrations run from the first file.
- A schema file may create only the plugin's own tables. Install and upgrade read the schema files exactly
  (comments and string literals are not SQL) and refuse a package whose files cannot be read so (an unterminated
  string or comment, an escaped backtick in a name, an executable comment `/*! */`, a table outside the `zstack`
  database, a name that is not a table name, a statement renaming a table), or that create a table of the platform
  (the `CREATE TABLE` and `CREATE VIEW` names of the platform's own schema files in the war, `FeaturePluginVO`,
  `schema_version`) or of another installed plugin, or a table that exists and is not left by an earlier install
  of the same plugin (its schema history marks those). A schema file that alters a platform table is not refused;
  an uninstall does not undo it.
- A plugin's table may carry a foreign key only onto the primary key of a platform resource table whose entity the
  contract lists, with `ON DELETE CASCADE`, the platform's own way to remove dependent rows (as `security-group-hits`
  does onto `SecurityGroupRuleVO` and `guest-partition-grow` onto `VmInstanceEO`): no foreign key onto another plugin's
  table or onto any other column. The packer and the install do not check this. Two consequences for a plugin author: a
  platform upgrade that changes such a table must deal with the plugin's constraint (a check of installed plugins before
  an upgrade is planned, not built); and a restore of an uninstall backup cannot bring back rows whose resource is gone:
  the resource stays deleted, and the dump, which mysqldump writes with foreign key checks off, puts such rows back
  pointing at nothing, where no cascade removes them.
- The tables of every installed plugin and module package are read from their packages in the plugin repository.
  While one of those packages is missing or cannot be read, an install or upgrade whose schema files create a
  table that exists already, and the uninstall or data removal of a plugin with tables or API timeouts, are
  refused naming that package: bring the package back (`zstack-ctl plugin add`) first. So is an uninstall whose
  own schema files, or the platform's schema or config files in the war, cannot be read.
- Storing a package in the upload repository (`~zstack/plugin-repo`) under a file name it already holds replaces
  that file when its content differs and is not a package an installed plugin, this node's records or the boot
  records of its plugins taking effect with a restart refer to; otherwise the store is refused (`package <name>
  already exists in <folder>`; at an install, `another package named <name> already exists in <folder>`). This
  holds for `zstack-ctl plugin add` (which the API's upload and a node's sync from a peer run, under the uploaded
  file's name) and for an install (which keeps the installed package as `<id>-<version>.zpkg`). A replaced file may
  be the package a removal still needs (the one a removal record names, or the one whose data a rollback kept):
  that removal is then refused until those bytes are in the repository again.
- When a node cannot load a newly installed plugin, the management node undoes the install: `zstack-ctl plugin
  uninstall <id> --rollback` (the plugin leaves the desired state; a hot loaded plugin's data is kept, no cleanup
  statement runs), every running node unloads it, and then `remove-data <id> --sha256 <the package installed>
  --created ...` removes, after a backup, what that very install created: the tables and schema history its
  migrations created and the config values and timeouts that did not exist before, each checked again to be that
  package's own, and, for a plugin with `lifecycle.cleanup` statements, the rows they delete (what its load made in
  platform tables). An install over what an earlier install left (the schema history exists) reports nothing
  created: its undo removes nothing but those rows of a plugin with cleanup statements (`--created ''`); the undo of
  an upgrade (back to the version installed before) removes nothing. The install's error says the install is undone
  and, when that removal deleted something, what was removed, naming the backup file and the management node it is
  on; when nothing was left to remove, it adds nothing. Before that removal it makes the same check of every running
  node as an uninstall (above). If that removal cannot run (a node could not unload the plugin, still lists it,
  still has it loaded or does not answer) the data stays and the install's error says so, naming those nodes and
  why, and gives the undo's own removal: stop every management node, run `zstack-ctl plugin remove-data <id>
  --sha256 <sha256> --created <the names sent>`, then start them (`zsha2 stop-node` and `zsha2 start-node` on a
  zsha2 pair); not an uninstall through the platform (below). If the
  removal runs and fails (its backup refused, a statement failed), a plugin with cleanup statements' error says its
  data may be partly removed (the statements run after the backup and before the tables are dropped), quotes
  zstack-ctl's error and gives the way that finishes it: stop every management node, run `zstack-ctl plugin
  remove-data <id> --sha256 <sha256> --created <the names sent>`, then start them (`zsha2 stop-node` and `zsha2
  start-node` on a zsha2 pair); not an uninstall through the platform, which takes the whole package's data, not
  only what the install created, and finds nothing without a schema history table. A plugin without them says the
  data is kept, with zstack-ctl's error, and gives the same removal (run again, it finishes what a stopped one
  left). When the undo itself does not finish after its rollback, the error says what is kept and gives the same
  removal; when its rollback fails, it names none (the plugin may still be installed, and remove-data refuses an
  installed plugin).
- `zstack-ctl plugin uninstall <id> --rollback` by hand (to recover a node) keeps a hot loaded plugin's data and
  runs none of its cleanup statements (above); for a plugin taking effect with a restart and a module package it
  keeps the tables and config values and runs only the cleanup. zstack-ctl cannot unload a hot loaded plugin from
  a running management node, so by hand its rollback is refused, with nothing changed, while a management node
  may still run the plugin (above): uninstall the plugin through the platform instead (which removes its data
  after a backup), or, to keep the data, stop those management nodes, run the rollback again, then start them
  (`zsha2 stop-node` and `zsha2 start-node` on a zsha2 pair); the platform's uninstall is offered only when its
  checks pass (above). The data it keeps is removed in one of the two ways its output names (above): the
  platform's API uninstall when it finds the data, or `zstack-ctl plugin remove-data <id> --sha256 <sha256>` with
  every management node stopped.

## Hosts that refuse or fail a plugin's kvmagent part

- The management nodes load a plugin first; then each node pushes its kvmagent part to the connected hosts it
  manages, and a host that is connecting or disconnected gets it from the kvm playbook when it connects. What a
  host answers never fails or undoes the install or upgrade: "installed on the platform, not yet on every host" is
  a normal state, and the plugin list shows it.
- Both ways lay the same archive, which zstack-ctl cuts from the package: its files owned by root, each with its
  mode in the package less group and other write (644, or 755 for an executable, as usually packed); folders 755.
  The agent imports a plugin's modules without writing a bytecode cache, and first removes any `__pycache__` folder
  in the plugin's `kvmagent/` folder; a module imported later, from a function, is not covered, so a plugin imports
  its bundled libraries at module level.
- `kvmagent.packages: agent/rpms/{os}-{arch}/` holds rpm files built for the hosts. They are installed when the
  plugin package is uploaded (`yum localinstall` without repositories) and when a host is deployed or added (the
  kvm playbook, with the platform's repository). An rpm is installed only if the host has no package of its name
  and none of the names it obsoletes (any obsoleted name counts, whatever its version condition), or has them
  because an install of this plugin added them (so a plugin may upgrade its own packages). Otherwise nothing is
  installed and the install is refused with `the dependency package <name> of plugin <id> is installed on the host
  already and not by the plugin` or `the dependency package <name> of plugin <id> obsoletes <host package>, which
  is installed on the host already and not by the plugin`. The host records the names of the plugin's own rpms that
  its installs added (`<id>.packages` beside the plugin's archive); dependencies the playbook pulls from the
  platform's repository for them are not recorded and stay on the host after the uninstall. An rpm's own scriptlets
  run as root at install and at erase; what they do is the plugin author's responsibility. A package the plugin
  installed stays on the host, also across the plugin's upgrades, until the plugin's uninstall erases it
  (`rpm -e`): a connected host erases it at the uninstall, a host that was not connected at its next deploy, and one
  that another package still needs is logged and left, erased at a later uninstall or deploy. A host deploy that
  runs with a management node's older index while an install applies can erase the packages of a plugin the host
  has just loaded; the plugin then runs without them until that host's next deploy. The plugin's folder on the host
  is replaced at each upgrade: a plugin keeps no data there.
- An install, upgrade or uninstall answers once the connected hosts it pushed to have answered, or after at most 15
  seconds per management node: each node waits for its own hosts, and the other nodes are asked one after another,
  so the answer can come up to 15 seconds later for each of them. After an install or upgrade, a host that has not
  answered by then is listed as `Waiting` until its answer or its next connection; after an uninstall no host is
  listed as waiting, and a host the push did not reach is reconnected.
- A host refuses the plugin (`Refused`) when its plugin contract or SDK version does not satisfy the plugin
  (`requires.contract` / `requires.sdk`), and fails it (`Failed`) when the plugin cannot start there. In both
  cases the host keeps the version it ran before: loaded, on disk and in its package record, so a kvmagent restart
  loads it again; after a refused or failed first install it runs nothing of the plugin. A later version the host
  accepts upgrades it as usual. Such a host is not reconnected: a connected host runs the platform's kvmagent, so
  a reconnect would not change its answer.
- A host the push did not reach (no answer, or it could not take the archive, e.g. dependency packages not
  installed at upload) is reconnected once and gets the plugin from the kvm playbook (`Waiting` until then).
- The plugin list (`GET /feature-plugins`, the License page) gives each plugin `deployingHosts`, the number of
  such hosts, and `hostStates`: at most 20 of them, refused and failed first (and one waiting host kept when any
  waits), with host uuid and name, state, the version the host still runs and the reason. Like every plugin API,
  the list is admin only: it answers a session of the admin account and refuses other accounts and calls without a
  session; the License page shows other accounts no plugin. They are kept as the host's system tag
  `featurePlugin::deploying::<id>[::<state>::<version>::<reason>]`, so every management node and a restarted one
  list the same. The reason is stored as the tag column takes it: a character outside the Basic Multilingual
  Plane becomes U+FFFD, a line break or other control character a space, and it is cut to 512 characters; a
  reason that still cannot be written is replaced by "the reason could not be recorded, see the management node
  log". Writing a mark never fails a host's connection or the push to other hosts. The page shows
  "部分物理机未运行" (some hosts do not run it) with each host and its reason, or
  "部分物理机部署中" while hosts only wait for their connection.
- A refusal's reason names the plugin contract (or SDK version) of the host's kvmagent ("the plugin contract 1.0 of
  the platform ..."). A host whose kvmagent is older than the platform's (it was not reconnected after a platform
  upgrade) refuses for that reason, and reconnecting it, which deploys the platform's kvmagent, cures the refusal.
- The state clears when a later push is loaded, when the host connects and loads the plugin, when the plugin is
  uninstalled, or when the host is deleted. A further change of the plugin clears the refused and failed marks of
  disconnected hosts (they get the plugin when they connect). A refused host takes a version it
  accepts, or the plugin after a platform upgrade; a failed host is retried by reconnecting it once the cause is
  fixed. Reconnecting a host that kept an older version (a management node restart reconnects its hosts) lets the
  kvm playbook lay the platform's version down again: the host then runs nothing of the plugin and is listed as
  refused or failed with the reason its kvmagent gave at start.
- A plugin's agent part registers and removes HTTP paths only under `/plugin/<id>/` (async, sync, raw and raw
  stream alike). The rule holds for every plugin, whatever its contract version or SDK range, and it is checked when
  the agent part loads (at the agent's start and when a plugin is installed or upgraded on a connected host). A load
  that registers or replaces any other path, a path of the platform's agent above all, fails with `the agent part
  registers <path>, which is not under /plugin/<id>/`. A load that removes one fails with `the agent part removes
  <path>, which is not under /plugin/<id>/`. The host reports the plugin `Failed` with that text, the plugin is
  stopped, and every path the load registered, replaced or removed has its handler from before the load back, so the
  platform's commands answer as before. A path a plugin registers or removes later (from a thread or a timer) is not
  checked. `zpkg_tool.py` refuses the same when packing (`agent-path: <path> in <file>`): a path passed to
  `register_async_uri`, `register_sync_uri`, `register_raw_uri`, `register_raw_stream_uri` or `unregister_uri` that
  is a string, a name bound at module or class level of the agent part's files to strings only (`ECHO_PATH`,
  `self.ECHO_PATH`, `MyPlugin.ECHO_PATH`), or such joined with `+`; a path built otherwise (formatted, computed, a
  local variable) is left to the host's check at load. Command hooks (`register_before_command`,
  `register_after_command`) on platform paths are unaffected.

## Plugins taking effect with a restart

- Installing, upgrading or uninstalling an `R` plugin marks it `PendingRestart`; the management nodes take it
  when they restart: "立即重启生效" on the License page or `zstack-ctl plugin apply` on a node restarts them and
  records the result in `<dataDir>/feature-plugins/apply-result.json` (`mode`, `step`, nodes, changes undone,
  uninstalls kept), on both nodes of a pair. On a zsha2 pair whose two nodes run, the nodes restart one at a time
  (`mode: rolling`): the node without the VIP first while the VIP node serves; then the VIP node's nginx sends UI
  requests to the other node while the VIP node restarts, and back when its UI is ready. Otherwise all nodes stop
  and start again (`mode: full`). The License page shows the progress at the top and asks to reload when done.
  The REST API on the VIP (port 8080) is not moved: it does not answer while the VIP node restarts.
- A plugin's `lifecycle` takes the same `inUseQueries` and `cleanup` as a module package's `uninstall.yaml`
  (below): the checks keep it installed while its data is in use, the cleanup deletes the data it made for itself
  when it is uninstalled (not upgraded): an `R` plugin's when its files leave the war at the restart, an `H`
  plugin's when it is removed. A plugin's check gives its `message` as one text or as the text in each page locale,
  `message: {zh-CN: "…：{rows}", en-US: "…: {rows}"}` (other locales are let through). `zpkg_tool.py` and
  zstack-ctl refuse every other message given (an empty text, a list, a number, a bool, a map without both locales
  or with an
  empty or non-text value) with `lifecycle.inUseQueries message must be a text or give both zh-CN and en-US:
  <message>`; a check without a message or a statement that is not one `SELECT` is zstack-ctl's to refuse, at
  install, and a `lifecycle` or `inUseQueries` of another shape is a problem of `zpkg_tool.py` (`lifecycle must be a
  map: …`, `lifecycle.inUseQueries must be a list: …`). The uninstall check answers such a check's `message` in
  zh-CN and `messages` with both; the License page shows its locale's text. For a module package's `uninstall.yaml`
  (below) `module_tool` checks only that a message is given; zstack-ctl applies the same message rule at install to
  module packages too.
- A `lifecycle.cleanup` statement is `DELETE FROM <table>` or `DELETE FROM <table> WHERE <condition>`, one per
  entry, without `WHERE` only on a table the plugin's schema files create, and without `SELECT`,
  `USING`, `JOIN`, `ORDER BY`, `LIMIT` (outside `'…'` literals), `#`, `;`, `"`, `` ` ``, `$` or `\`: the rows it
  deletes are fixed by its table and its condition, so the removal's backup can hold them before it runs. Not
  covered: a non-deterministic condition (`NOW()` and the like, `RAND()`, `UUID()`, a user variable), whose rows the
  dump and the delete may differ on.
  `zpkg_tool.py`, in every mode, and zstack-ctl's `add`, `check` and `install` refuse another form, with `--` and
  `/* */` comments taken out first, as zstack-ctl's `cleanup_reason` does, with the same text: ``lifecycle.cleanup
  takes one DELETE FROM <table> [WHERE <condition>] per entry, without WHERE only on a table of the plugin, and
  without SELECT, USING, JOIN, ORDER BY, LIMIT, # ; " ` $ \: <statement>``; a `cleanup` that is not a list is a
  problem of `zpkg_tool.py` (`lifecycle.cleanup must be a list: …`).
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
  `zstack-ctl plugin uninstall <id> --rollback` on one node (the database is shared; for a hot loaded plugin it
  is refused while a management node may still run the plugin, see the uninstall section), then `zstack-ctl
  start_node` (`zsha2 start-node` on a zsha2 pair) on each node.

## Module packages

A module package (`type: module` in `plugin.yaml`) delivers a change to a released platform module, e.g. a
customer requirement, to a cloud running a given platform build, before the next release. It replaces every
file the module owns with the files of a newer build of the same branch: the module's jars and configuration in
the war, its files in the war's kvmagent package, its UI apps and BFF files, and its own database migrations.
It always takes effect with a restart (`R`).

- `build/modules/modules.yaml` defines the modules and the sources each owns (Maven modules, conf files,
  kvmagent files, UI apps, BFF files); a module's migrations live in `conf/db/modules/<module>/` and may only
  create tables (`CREATE TABLE IF NOT EXISTS`) or add columns and indexes with `CALL ADD_COLUMN` /
  `CALL CREATE_INDEX`. A source no module owns is the core and changes only with a platform release, as do the
  `releaseOnly` paths. The build writes the table generated from it into the war:
  `module_tool.py ownership` (`WEB-INF/classes/modules/ownership.json`).
- A module lists the page slots its pages offer plugins as `uiSlots` (e.g. `{slot: detail.tab, resource:
  VmInstance}`); its packages carry them as `provides.uiSlots`, and plugins may use them while such a package is
  installed (see "Plugins building on a module package").
- Pack: build the war and the UI package from the branch with the change, then
  ```
  python3 build/feature-plugin/module_tool.py pack --modules build/modules/modules.yaml \
      --workspace <dir holding zstack/, zstack-utility/, zstack-ui-next/> \
      --platform <unpacked war of the customer's build> --war <unpacked war of the new build> \
      --ui <zstack_ui.tgz of the new build> --module <name> [--module <name> ...] --seq <n> \
      --key <private key> --out <dir>
  ```
  It refuses a change to the core or to a module not packed, and adds to `requires.modules` the packed modules
  whose new classes another module uses, also a field or getter a Groovy class reads by name (packing one of them
  alone is refused). A requirement no scan finds (a Groovy `def`, a property of a super class) is declared with
  `--require <module>:<module>`; both modules are packed in the same run. The package id is
  `<module>-module`, its version `<platform version>.<seq>`; it installs only on the build of `--platform`.
- Install, uninstall and "立即重启生效" on the License page, as for `R` plugins. At the restart each node backs up
  the files it replaces (`<dataDir>/feature-plugins/modules/<module>/backup/`) and lays in the package's files;
  hosts take the new kvmagent files when they reconnect. Uninstalling restores the backup. A package another
  installed package requires is uninstalled after it.
- Data the module writes must stay readable by the platform's own version of the module, or the nodes cannot start
  after the package is uninstalled (plugin apply then undoes the uninstall): put new data in new tables or attributes
  rather than new values of fields the platform already reads. Where that cannot be done, declare a check for it in
  `uninstall.yaml` (below); reviews look for one.
- `conf/db/modules/<module>/uninstall.yaml` goes into the package's `lifecycle`:
  ```
  inUseQueries:      # data that keeps the package installed; {rows} lists up to ten rows found
    - sql: "SELECT p.name FROM IAM2ProjectVO p, IAM2ProjectAttributeVO a WHERE ..."
      message: "以下项目使用了…，请先…：{rows}"
  cleanup:           # data of the module deleted when the package is uninstalled
    - "DELETE FROM EventSubscriptionVO WHERE uuid IN ('…')"
  ```
  Each entry is one statement (`SELECT` or `DELETE`) without `; " ` $ \`, the mysql command line gets it inside a
  double-quoted shell argument; packing and installing refuse others. The checks run when the uninstall is asked
  for (the License page's confirmation, `GET /feature-plugins/{id}/uninstall-check`,
  `zstack-ctl plugin uninstall <id> --check`) and again before a restart takes it: data found then keeps the package
  installed this time (`keptPlugins`), the other changes go ahead. The cleanup runs when a node restores the
  platform's files of a package uninstalled, not upgraded; a statement that fails is only reported.
- Register each package delivered to a customer:
  `module_tool.py register --registry <delivered.yaml> --package <zpkg> --customer <name>`.
- A release must keep what was delivered: `module_tool.py release-check --registry <delivered.yaml>
  --workspace <dir> --refs zstack=HEAD,premium=HEAD,zstack-utility=HEAD,zstack-ui-next=HEAD
  --out <unpacked war>/WEB-INF/classes/modules/included.json` fails when a change of a registered package
  (its Change-Id, or the patch id of a commit without one) is not in the release, or when a statement of a module
  migration is not in `conf/db/upgrade/`; a package's migration is merged into the upgrade script of the release.
  `included.json` lists the packages the release replaces: after upgrading to it, zstack-ctl drops them and their
  backups (`plugin upgrade-check` names them).

## Test

- zpkg_tool and module_tool: `python3 -m unittest test_zpkg_tool test_module_tool` in this directory.
- kvmagent part of the example:
  `PYTHONPATH=src/main/zpkg/agent/kvmagent python3 -m unittest discover -s src/test/python` in `examples/net-probe`.
- On a test environment: a package signed with a key whose public key is not in the war's
  `WEB-INF/classes/featurePluginKeys/` installs only with `featurePlugin.allowUnsigned = true` in
  `zstack.properties`. Upload and install it on the License page; a higher version upgrades it in place.
- Install and uninstall through the License page or the API: `zstack-ctl plugin install` on a running node
  does not load the plugin until the next plugin operation or restart.
