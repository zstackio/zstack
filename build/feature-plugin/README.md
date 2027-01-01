# Feature plugins

A feature plugin is a signed `.zpkg` that installs, upgrades and uninstalls on a running cloud from the
License page. It has up to five parts, each optional:

- a management node part (Java);
- a part in the agent of the KVM hosts, the kvmagent (Python);
- a program on the cloud routers, one static executable for each CPU type;
- a part in the console proxy of the management nodes (Python);
- a UI part: pages, parts of pages and texts of the Cloud UI (React, Module Federation).

It takes effect within seconds, without restarting the management nodes, and is written against the plugin contract of
the platform ([The plugin contract](#the-plugin-contract)).

| Path | What |
| --- | --- |
| `zpkg_tool.py` | builds, checks, packs and signs a plugin; `gen-contract-list` lists a platform's contract classes (`zpkg_tool.py --help`) |
| `contract-services.txt` | the platform services and extension interfaces of the plugin contract, kept by hand |
| `ui-exports.txt` | the names the UI of each contract exports from its shared `@zstack` modules and the names of its lists and pages, generated |
| `template/` | a management node part to start from: Maven project woven with AspectJ, `plugin.yaml` for contract 1.8 |
| `examples/net-probe/` | a complete plugin: management node and kvmagent parts here, the UI part in zstack-ui-next `packages/products/cloud/feature-plugins/net-probe` |

## Contents

*Reserved* marks an interface that no plugin uses yet. It is open, and the packer and the platform accept it, but it
may still change until the first plugin uses it: tell the developers of the platform before you build on one. For this
release a test package of the platform uses some of them on an environment, the others have only been compiled and
packed, not run.

**Begin**

| You want to | Read |
| --- | --- |
| begin a project and declare its beans | [Start a plugin](#start-a-plugin) |
| build, check, pack and sign a package | [Build](#build), [Test](#test) |
| know what the contract is, what it opens and what contracts 1.9 through 1.11 add | [The plugin contract](#the-plugin-contract) |
| move a package to contract 1.8 | [What contract 1.8 changes for earlier packages](#what-contract-18-changes-for-earlier-packages) |
| name the hosts a package is for | [Limit a plugin to tested KVM hosts](#limit-a-plugin-to-tested-kvm-hosts) |
| change the platform, and a test says that a plugin uses the name | [Names the released plugins use](#names-the-released-plugins-use) |

**Take part in what the platform does (management node)**

| You want to | Read | With |
| --- | --- | --- |
| know that an API is done | [Told when an API is done](#told-when-an-api-is-done) | `MessageDoneHook` |
| know of logins and other saved audit records, or that a management node joins or leaves | [Peer changes and saved audits](#peer-changes-and-saved-audits) | `AuditRecordHook`, `ManagementNodeChangeHook` |
| know that a resource was created, changed or deleted | [Committed resource changes](#committed-resource-changes) | `ResourceChangeHook` (reserved) |
| hear the events of the platform | [Platform events](#platform-events) | `EventFacade` |
| make up for what was done while the plugin was disabled or being upgraded | [Operations done while the plugin was away](#operations-done-while-the-plugin-was-away) | |
| decide one of the platform's own checks | [The plugin contract](#the-plugin-contract) | `CheckDecider` (the ids of 1.9 reserved) |
| refuse an operation on a VM, a volume or a snapshot, or a run of a scheduled job | [Operation checks](#operation-checks) | `OperationCheck` (the names of 1.9 reserved) |
| keep a VM off some hosts, or prefer some | [Host candidates](#host-candidates), [Soft host preference](#soft-host-preference) | `HostCandidateFilter`, `HostCandidatePreference` |
| have ill VMs moved to another host | [Ill VMs](#ill-vms) | `VmHealthCheck`; `VmHealthReview` (reserved) |
| check a host when it connects | [Host connect check](#host-connect-check) | `HostConnectHook` |
| know what the platform does when one of these calls hangs | [A call that does not end](#a-call-that-does-not-end) | |
| give settings of the platform another default | [Another default for settings of the platform](#another-default-for-settings-of-the-platform) | `DeclaredDefault` |
| give texts and built-in events of the platform other words | [The plugin contract](#the-plugin-contract), "Texts of the platform" | `ui/terms.json` |
| give an error of the platform other words | [Other words for an error of the platform](#other-words-for-an-error-of-the-platform-contract-19) | `global-error-<locale>.<plugin id>.json` (reserved for the platform's codes) |
| offer more guest systems for images and VMs | [More guest systems](#more-guest-systems-contract-19) | `classes/guestOs/` (reserved) |
| run a command in a guest | [A guest command without a guest file](#a-guest-command-without-a-guest-file) | `GuestToolsExecuteCommandMsg` |
| give a listener of a load balancer another certificate | [Another certificate for a listener](#another-certificate-for-a-listener-contract-19) | `APIChangeLoadBalancerListenerMsg` |
| run a command on an image server | [Commands on a server over SSH](#commands-on-a-server-over-ssh-contract-19) | `Ssh` (reserved) |

**Data, settings and jobs of the plugin (management node)**

| You want to | Read | With |
| --- | --- | --- |
| open an API to the members of a project | [Project access](#project-access) | `RBACInfo` |
| let users query the plugin's rows | [Query APIs of a plugin](#query-apis-of-a-plugin), [Validating a plugin's query filters](#validating-a-plugins-query-filters) | `@Inventory`, `APIQueryMessage` |
| give a row an owner and a type of its own | [Plugin resource types](#plugin-resource-types) | `ResourceVO` |
| limit what an account can use | [Limits per account](#limits-per-account) | `ResourceQuota` (reserved) |
| have settings, for the cloud or for one resource | [Per-resource settings](#per-resource-settings) | `@GlobalConfigDefinition`, `@BindResourceConfig` |
| take an option along with an operation of the platform | [System tags on existing operations](#system-tags-on-existing-operations) | `@TagDefinition` |
| run a long task with progress | [Plugin long jobs](#plugin-long-jobs) | `@LongJobFor` |
| send many small changes in a few commands | [Requests that can go together](#requests-that-can-go-together) | `CoalesceQueue` (reserved) |
| name an operation and its resource in the audit | [Operation records](#operation-records) | `<id>.auditApi.<message class>`; `APIAuditor` |
| keep a password or a key | [Secrets](#secrets) | `@EncryptColumn`, `@NoLogging`; `secretCommand`, `<secret>true</secret>` (both reserved) |
| bring a storage of a kind of its own | [Page slots](#page-slots) | `ExternalPrimaryStorageSvcBuilder`, `form.variant` (both reserved) |
| hand log records to a log server | [Plugin pages call the management node](#plugin-pages-call-the-management-node), "Plugin log categories" | `LogCategoryDriver` |

**On the KVM hosts**

| You want to | Read | With |
| --- | --- | --- |
| send data to the agent part and back | [Data for the agent part](#data-for-the-agent-part) | `KVMHostAsyncHttpCallMsg`, `AgentCommandPayload`, `sdk.mask_reply_fields`; `RESTFacade`, `sdk.report` (both reserved) |
| run something before or after a command of the agent, change a field of the command | [Agent command hooks](#agent-command-hooks) | `sdk.register_before_command`, `sdk.register_after_command`; `fields` with `kvmagent.commandFields` (reserved) |
| change the definition of a VM, a disk or a NIC | [VM definition and host facts](#vm-definition-and-host-facts) | `sdk.register_vm_xml_contributor`; with `operation`, for a running VM, reserved |
| report facts of the host, read its bonds and NUMA nodes | [VM definition and host facts](#vm-definition-and-host-facts), [Reading Linux bond members](#reading-linux-bond-members) | `sdk.register_host_fact_provider`, `sdk.get_bond_members`, `sdk.get_numa_topology` |
| keep the VMs running when a port without a business network is down | [Ports that carry no business network](#ports-that-carry-no-business-network-contract-19) | `sdk.exclude_business_nics` |
| hear the events of libvirt | [Libvirt events](#libvirt-events) | `sdk.register_libvirt_event` (reserved) |
| know that the packet filter was written anew, or that VMs were fenced | [Data for the agent part](#data-for-the-agent-part) | `sdk.register_firewall_refresh_event`; `sdk.register_ha_cleanup_handler` (reserved) |
| write a log, clean up before the uninstall, keep state | [State of the agent part](#state-of-the-agent-part) | `sdk.get_logger`, `sdk.register_uninstall_handler`, `sdk.data_dir` |
| bring rpm packages that the part needs | [Hosts that refuse or fail a plugin's kvmagent part](#hosts-that-refuse-or-fail-a-plugins-kvmagent-part) | `kvmagent.packages` (reserved) |
| read a running guest, change the packet filter | [Reading a running guest and taking the packet-filter lock](#reading-a-running-guest-and-taking-the-packet-filter-lock) | `sdk.domain_xml`; `sdk.query_guest_agent`, `sdk.xtables_lock` (both reserved) |
| measure hosts and VMs, for charts and alarms too | [Plugin pages call the management node](#plugin-pages-call-the-management-node), "KVM host gauge snapshots" and "Publishing gauges in ZWatch" | `sdk.register_metric_collector`, `HostMetricSubscription` (for VMs reserved) |
| know where the plugin does not run | [A plugin asks where it does not run](#a-plugin-asks-where-it-does-not-run), [Hosts that refuse or fail a plugin's kvmagent part](#hosts-that-refuse-or-fail-a-plugins-kvmagent-part) | `PluginDeploymentQuery` |

**On the cloud routers and in the console proxy**

| You want to | Read | With |
| --- | --- | --- |
| run a program on the routers, add lines to their haproxy, firewall and dnsmasq | [Router plugins](#router-plugins) | `RouterConnectHook`, `RouterPluginCommands`, `RouterFillIns` |
| the same on the instances of dedicated load balancers | [Instances of dedicated load balancers](#instances-of-dedicated-load-balancers-contract-19) | `vrouter.loadBalancerInstances` |
| look into the console connections | [A part in the console proxy](#a-part-in-the-console-proxy) | `consoleproxy` (reserved) |
| carry bytes between a browser and a host, for a terminal for example | [Bytes between a browser and a host](#bytes-between-a-browser-and-a-host-contract-19) | `ConsoleStream` |

**On the pages**

| You want to | Read | With |
| --- | --- | --- |
| build a page like the platform's own | [Cloud page components](#cloud-page-components), [Public page toolkit v1](#public-page-toolkit-v1), [Page addresses](#page-addresses) | `ui/routes.json`, `ui/menus.json`, `@zstack/design-biz-cloud/feature-plugin-v1` |
| add a tab, a field, a column, a tool or a card to a page of the platform | [Page slots](#page-slots) | `detail.tab`, `detail.field`, `list.column`, `list.toolbar`, `dashboard.card`, `list.action` |
| add an input to a form of the platform | [Page slots](#page-slots), "Creation forms" | `form.field`; one that must be filled in is reserved |
| read a value for each row of a list | [Page slots](#page-slots), "Columns of a list" | `list.column` with `FeaturePluginColumnCell` |
| have a column exported | [Page slots](#page-slots), "Columns of a list" | `"export": true` |
| show how many resources there are | [Selecting native controls](#selecting-native-controls), "Cards that count" | `dashboard.card` with `count` |
| add a button to the console of a VM | [Page slots](#page-slots) | `console.action` |
| search a list by one more field, hide a button of the platform | [Selecting native controls](#selecting-native-controls) | `list.filter`, `action.hide` |
| hide a field, a column or a setting of the platform | [Selecting native controls](#selecting-native-controls), "Hiding a field, a column or a setting" | `field.hide`, `column.hide`, `setting.hide` |
| show a setting on 全局设置 | [Settings on the global settings page](#settings-on-the-global-settings-page) | `globalConfig.field` |
| read and write from a page, run operations of the platform | [Plugin pages call the management node](#plugin-pages-call-the-management-node) | `useFeaturePluginQuery`, `useFeaturePluginAction`, `platformActions` |
| read what the pages of the platform show | [Public page toolkit v1](#public-page-toolkit-v1) | `gql`, `useFeaturePluginListQuery`, `useFeaturePluginAccount` |
| send a file as an image | [Sending a file as an image](#sending-a-file-as-an-image) | `useFeaturePluginImageUpload` |
| choose the order in which a list opens | [The order in which a list opens](#the-order-in-which-a-list-opens) | `list.defaultOrder.<list>` |
| let a user enter the only project or zone at once | [Entry into the only project or zone](#entry-into-the-only-project-or-zone) | `ui/defaults.json` |

**License, installation and removal**

| You want to | Read | With |
| --- | --- | --- |
| bind the package to a module of the license | [Require an add-on for a package](#require-an-add-on-for-a-package) | `license.addon` (reserved) |
| ask what the license allows | [Licensed platform capabilities](#licensed-platform-capabilities) | `PlatformLicenseQuery` |
| keep a package that is in use, clean up when it goes | [Uninstall, upgrade and the plugin's data](#uninstall-upgrade-and-the-plugins-data) | `lifecycle`, `PluginUsageChecker` |
| know what stays of the plugin while an administrator has it disabled | [Disable and enable](#disable-and-enable) | `managementNodeReady()` |
| know what a load, an installation and a start of a node do with the plugin | [Loading and lifecycle](#loading-and-lifecycle) | `lifecycle` |

The packer also knows `replace.block` ("A part in the place of a native one" in [Page slots](#page-slots)) and
`drivers/`. Each serves one kind of package that is made together with the platform. Ask the developers of the
platform before you use one.

## Limit a plugin to tested KVM hosts

Use the host release from `rpm -q zstack-release --qf '%{VERSION}'` and the architecture from
`uname -m` on the **compute host**. Use exact values including service packs and update levels.
The following example declares one target. Replace it with the combinations the plugin supports.

```yaml
requires:
  contract: ">=1.8"
applicability:
  hosts: [ky10sp3.2403-x86_64]
```

Each entry names one release and one architecture. Add an entry only for a supported pair.
Wildcards, empty lists, duplicates and another key beside `hosts` are rejected.
An architecture alone keeps the older check. Missing declarations carry no claim of compatibility.

The management tool checks all registered KVM hosts before installation or upgrade and again
when it reconciles plugin files. An empty inventory, an unknown release, conflicting host facts
or any unsupported pair blocks a constrained plugin. A KVM agent also checks its local pair
when loading the code. Do not infer host releases from the management node or the guest OS.
The host list does not constrain management node binaries, CPU model, CPU features, storage
or browser versions. Document additional dependencies and validate them separately.

Publish the tested environment and evidence against the exact signed package digest.
A declaration records the author's allowed targets. It does not prove a test passed.
Changing the declaration changes the package and requires a new signature and verification.

## Start a plugin

1. Copy `template/` and rename the artifact and the `id` in `plugin.yaml`. `requires.contract` names the lowest
   contract that has all the plugin uses; each section below says since when a thing is there.
2. A kvmagent part goes to `src/main/zpkg/agent/kvmagent/` and is declared as `kvmagent.plugins`; copy
   `examples/net-probe/src/main/zpkg/agent/` to start.
3. For a new Cloud page, create `packages/products/cloud/feature-plugins/<id>` in zstack-ui-next.
   Follow the [public page toolkit v1 example](#public-page-toolkit-v1) and use `featurePluginShared` and
   `featurePluginUsedExports` in the UI build. Choose an `iconKey` in `menus.json`. Use `FeaturePluginTable` for
   rows and `FeaturePluginFileInput` for file selection. Run `pnpm install` to update the workspace lockfile. The
   net-probe sample uses the public v1 toolkit for its list, task details and create dialog. It also declares a global
   search result type in `slots.json`.

The platform finds a bean that implements an interface of `org.zstack.header.plugin.contract` by itself. Any other
interface of the platform is declared at the bean in the Spring XML of the plugin: `Component` and `Service` (package
`org.zstack.header`), `GlobalApiMessageInterceptor`, `HostConnectHook`, `RouterConnectHook`, `PluginUsageChecker` (why
the plugin is still in use, the template has one) and `ExternalPrimaryStorageSvcBuilder`:

```xml
<bean id="BackendTls" class="org.zstack.plugin.sample.BackendTls">
    <zstack:plugin>
        <zstack:extension interface="org.zstack.header.plugin.sdk.RouterConnectHook"/>
    </zstack:plugin>
</bean>
```

A message in `serviceConfig/*.xml` without a `<serviceId>` is for the plugin's own service. The packer refuses the package
when no bean declares `org.zstack.header.Service`: it would install, and every one of these calls would fail.

Most examples below belong to a plugin `sample`. They leave out the imports and the plugin's own methods.

### Router plugins

A plugin may have a part for the cloud router (VPC routers and their HA peers). The router part is
`agent/vrouter/{x86_64,aarch64,loongarch64}/plugin`, one static executable per CPU type, declared in `plugin.yaml`:

```yaml
vrouter:
  binary: agent/vrouter/{arch}/plugin   # optional when fillIns is present
  guestOsTypes: [VyOS 1.2.0, openEuler 22.03]
  runOn: both                           # or master: only on the HA master
  limits: {memoryMiB: 64, cpuPercent: 10, pids: 32, dataMiB: 64}   # ceilings 128, 20, 64, 256
  permissions: [kernel-log, network]   # journal reading; the router's network namespace
  fillIns: [haproxy, firewall, dnsmasq]
  loadBalancerInstances: true           # contract 1.9: also on the instances of dedicated load balancers
```

The router receives only the signed router part of the package. The management node checks it before sending (the
publisher signature, the manifest digest of each file, and the id and version installed) and the router checks the
signature again, against the public keys the management node puts on it before each delivery. A plugin a router
cannot take (its CPU type, OS or runtime), whose part fails a check or that does not run on every management node
stays out of that router's set and shows Refused there: the router keeps the version it has, and the other plugins and
removals still go. zvr runs the program as an unprivileged uid under the limits, with a private /tmp and a data folder of
`dataMiB` (its working directory, which it can also use by the path the system gives for it; no other plugin can read
it), restarts it after a crash (1, 2, 4 s, then Failed), and passes it the plugin's commands and the router's events.

The program serves HTTP on the unix socket given by `--socket <path>`:
- `POST /<op>`: a command the plugin's management node part sent with `RouterPluginCommands.post(router, op, json,
  completion)` (64 KiB, 30 s);
- `POST /events`: `{"event": "init" | "nic-added" | "nic-removed" | "ha-state-changed", "data": {...}}`, with the
  router facts;
- `GET /metrics` (optional): Prometheus text, only names starting with `zstack_plugin_<id>_` are exported.
A read-only facts query (`GET /facts/router|routes|iptables|conntrack`, once a second each) is served on the socket
named `zvr` next to the program's socket.

Since 1.9 a program can also ask zvr for two things it does not see from its own process and file space:
- `GET /facts/services`: a line `<name> <seconds since the start>` for each running process of `zvr`, `haproxy`,
  `gobetween`, `dnsmasq`, `charon` or `charon-systemd` (IPsec), `ipvsHealthCheck` and `keepalived`. A service without a
  line does not run.
- `GET /facts/log/<name>`: the last 256 KiB of the log of `haproxy`, `gobetween`, `dnsmasq`, `charon`,
  `ipvs_health_check` or `snat_conntrack`. The first line may be cut. A program reads no other log, zvr's own included.

```go
zvr := &http.Client{Transport: &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
	return (&net.Dialer{}).DialContext(ctx, "unix", filepath.Join(filepath.Dir(socket), "zvr"))
}}}
rsp, err := zvr.Get("http://zvr/facts/log/haproxy") // {"name": "log/haproxy", "output": "...", "truncated": true}
```

An `error` in the answer says that the fact could not be read, for example because the service has not written a log.

A plugin changes what zvr itself writes only through `RouterFillIns.set(router, set, completion)`: haproxy
lines per listener (allow-listed statements, sample fetches and server options; files as `@file:<name>`; backends
only at IP addresses outside the router), firewall chains `ZSP<first 8 hex of sha256(id)>*` with observe or policy
jumps (IPv4 and IPv6), and dnsmasq records. A set with a line or a slot that is not allowed, or that zvr cannot store,
changes nothing: the plugin's previous set stays in effect. Then the checker of haproxy, the firewall or dnsmasq reads
the resulting configuration. Where it refuses the plugin's lines, that listener, table or service runs without them, and
without those of the previous set. In both cases the plugin is Failed on that router with the reason. The plugin list
(`GET /feature-plugins`) shows this in `routerStates`: at most 20 routers that do not run the plugin as they should,
each with `routerUuid`, `routerName`, `state` and `reason`. So check what a
user types before it goes into a line. Call `set` in `RouterConnectHook.onConnected`, in `onPoll` and whenever the
plugin's data changes, and use `postWithPeer`/`setWithPeer` for HA pairs. A set
the router already has is sent again only after a reconnect and every five minutes, so a plugin keeps no record of
what it has sent, and a set lost on the way goes out with the next poll. A set takes at most 256 lines in one place, or
2000 DNS records, and 128 files of up to 64 KiB, 4 MiB in total; the files of all plugins on a router stay within
16 MiB, past which the router refuses the set.
Server options that two plugins give one listener are joined in the order of the plugin ids; where they contradict each
other, the last one counts and both plugins show Running. A router whose networks have no DNS service of the router runs
no dnsmasq: DNS records given to it wait there until it does.
Give a file a name that contains a digest of its content: haproxy reads it only when it starts, and new content under
the same name does not restart it. A change of a set rewrites only the listeners whose lines or files it changes.
An observe jump sees the packets of its direction before the router's own rules, a policy jump those that these rules
leave to the default action. zvr puts the jumps in place again after each change it makes to the firewall. When a network
joins the router, that takes about a second, in which an observe jump misses its packets.

These words of haproxy can be used. Another one is refused, and the reason names it:

- `haproxyFrontend`: `acl`, `http-request`, `http-response`, `tcp-request` (`content` or `connection` with `accept`,
  `reject` or `track-sc0`, and `inspect-delay`), `capture request header <name> len <n>`, `use_backend` with a backend
  of the plugin, `timeout`, `option` and `compression`.
- `haproxyBackend`: `backend`, `mode`, `server`, `default-server`, `balance`, `cookie`, `http-check`, `retries`,
  `http-reuse`, `stick-table`, `stick on`, and those of `haproxyFrontend` but for `tcp-request connection`, `capture`
  and `use_backend`.
- `haproxyDefaults`: `timeout`, `option`, `balance`, `retries`, `http-reuse` and `compression`. `haproxyGlobal`: the
  `ssl-default-...` lines and some `tune.` values.

The actions of `http-request` and `http-response` are `set-header`, `add-header`, `del-header`, `set-var(...)`, `allow`,
`deny` and `return`, for a request also `set-path`, `set-pathq`, `set-uri`, `set-query`, `redirect`, `tarpit` and
`track-sc0`, for a response also `set-status`. `track-sc0`, `stick-table` and `stick on` came with 1.9. The haproxy 2.1
of an older router knows neither `return` nor `set-pathq`. Quotes, backslashes and paths of files are refused.

A server option is for every server of the listener (`*`), for an address, or, since 1.9, for an address and port. The last
one is for a server that a listener reaches on more than one port, one for each of its forwarding rules. Of the keys that
fit a server only the most exact one counts.

```java
set.haproxyServer(listenerUuid, "192.0.2.10:443", "ssl verify none check-ssl");       // not its port 80
set.haproxyServer(listenerUuid, "[2001:db8::10]:443", "ssl verify none check-ssl");
```

Since 1.9 a plugin can keep a client on one server of its own backend and limit what one client does. Both need a table
in a backend of the plugin: `stick-table type ip|ipv6|string [len <n>] size <n> expire <time> [store <counters>]`.
`stick on <sample>` in that backend keeps a client on its server. Among the listener's lines `http-request track-sc0
<sample> table <backend>`, or `tcp-request content|connection track-sc0 ...`, counts a client. The counters are `conn_cur`
and, each with its period, `conn_rate`, `http_req_rate`, `http_err_rate`, `bytes_in_rate` and `bytes_out_rate`; a condition
reads one with `sc0_` before its name and its table in brackets.

```java
String app = "zsp-" + id8 + "-app", rates = "zsp-" + id8 + "-rates";    // id8: first 8 hex of sha256(id)
set.haproxyFrontend(listenerUuid, "http-request track-sc0 src table " + rates,
        "http-request deny deny_status 429 if { sc0_http_req_rate(" + rates + ") gt 100 }", "use_backend " + app);
set.haproxyBackend(listenerUuid, "backend " + app, "mode http", "stick-table type ip size 20k expire 30m", "stick on src",
        "server s1 192.0.2.10:80", "server s2 192.0.2.11:80",
        "backend " + rates, "stick-table type ip size 20k expire 60s store http_req_rate(10s)");
```

The tables of a plugin at one listener hold at most 100k entries together, about 35 MB of the router's memory when they
are full. Lines for every listener (`*` as its uuid) make these tables at each one, and nothing limits the sum. An entry
stays at most 24 hours and a string has at most 128 characters. The tables live in the haproxy process. They are empty
again after a change of the listener and on the router that takes over in an HA pair, and an old router whose haproxy
1.6 runs as several processes gives a client the limit once in each. Where two plugins count the clients of one
listener, only the first in the order of the ids does, and the limit of the other never applies.

A DNS record is a line of dnsmasq: `address`, `host-record`, `cname`, `txt-record`, `srv-host`, `ptr-record`, `domain`,
`server` and `local` for a named domain, and since 1.9 `mx-host` with its host, `naptr-record` and `caa-record`. Blanks
and `#` are for the texts of a `txt-record` only, since 1.9, each text in double quotes and at most 255 characters long.
A router whose dnsmasq is older than 2.80 does not know `caa-record`; the plugin is Failed there and gives that router
no record at all. A domain in `address`, `server` or `local` and an alias in `cname` belong to the plugin that gave them
to the router first: a set of another plugin that names one of them is refused, and the reason names the owner. A
domain below it is free.

```java
set.dnsmasq("host-record=mail.example.local,192.0.2.20", "mx-host=example.local,mail.example.local,10",
        "caa-record=example.local,0,issue,ca.example.com", "txt-record=example.local,\"v=spf1 mx -all\"");
```

Before a platform goes back to a version without router plugins, uninstall the plugins with a router part, also those
that are disabled; `zstack-ctl rollback_management_node` names them and changes nothing until then. The older router agent
writes firewall rules again that it cannot read in full, and leaves out the conditions it does not know: a rule that drops
the traffic above a limit then drops all of it. While the management node runs, uninstall them on the page and wait a
minute for the connected routers to drop the parts. When it does not run, `zstack-ctl plugin uninstall <id>` does it; the
routers keep the parts then, so restart them after the rollback.

Autowire `RouterPluginCommands` and `RouterFillIns` into the plugin's own beans (`@Autowired`): each injection gets
an instance bound to the plugin that defined the bean's class, so no call names a plugin and a plugin reaches only its
own program and fill-ins. A lookup by name, or a bean of the platform, gets none. This binds plugins that use the contract as written; a
plugin that reaches another plugin's beans through Spring itself (reflection, `resolveDependency` with a descriptor of
another plugin's field, `autowireBean` on another plugin's class) can get that plugin's instance, which is the same
boundary as raw HTTP below. `VirtualRouterAsyncHttpCallMsg`
refuses `/pluginruntime/` and `/plugin/` paths. A plugin that posts to a router's zvr port over raw HTTP
(`RESTFacade`) is not stopped: that is the trust of the native command channel, which every plugin able to command a
router already has.

`RouterConnectHook.onConnected` runs while the router connects: DHCP, SNAT, virtual IPs, port forwarding, elastic IPs
and load balancers are set, and lines given here are in what the platform writes after it. Routes, VPC DNS, flow
meter, OSPF, multicast, IPsec and firewall rules can still follow; the first `onPoll`, which comes with the next ping
of the connected router (every 15 seconds by default), finds them all. While a router connects, the delivery of its
plugins has 10 seconds and then each hook 10 seconds, because the routes, IPsec and the firewall rules of this router
wait for them; a command the hook sends to its program ends after 7 seconds there. `onConnected` should only write
lines and leave everything slow to `onPoll`, which has 30 seconds, a command in it 20. A delivery that takes longer
goes on beside the connect, and the hook gets its event again with the next poll. Keep incremental work in `onPoll`
and tolerate skipped and repeated calls. `onConfigured(context, part, completion)` saves a plugin the wait for
the next poll: it runs a second after the platform changed a part of a connected router (`loadBalancer`, `firewall`,
`eip`, `dns` and others, see the interface). A command the router answers with `success: false` is not reported, an
answer without that field is. A call can be lost, so do the same work in `onPoll`.

For example, this bean has the listeners it chooses speak TLS with their backends. The package declares
`fillIns: [haproxy]` and needs no program on the router; `premium/feature-plugins/lb-backend-https` is a whole package
of this kind.

```java
public class BackendTls implements RouterConnectHook {
    @Autowired
    private RouterFillIns fillIns;

    private void send(String routerUuid, Completion completion) {
        RouterFillInSet set = new RouterFillInSet();
        for (String listenerUuid : listenersOf(routerUuid)) {
            set.haproxyServer(listenerUuid, "*", "ssl verify none check-ssl");
        }
        fillIns.set(routerUuid, set, completion);
    }

    @Override
    public void onConnected(RouterConnectContext context, Completion completion) {
        if (context.hasPluginChannel()) {
            send(context.routerUuid(), completion);
        } else {
            completion.success(); // the plugin's part is not on this router
        }
    }

    @Override
    public void onPoll(RouterConnectContext context, Completion completion) {
        send(context.routerUuid(), completion);
    }

    @Override
    public void onConfigured(RouterConnectContext context, String part, Completion completion) {
        completion.success(); // at once: the next poll repeats what fails here
        if ("loadBalancer".equals(part)) {
            send(context.routerUuid(), new NopeCompletion());
        }
    }
}
```

Use a fresh staging directory containing only `plugin.yaml` and the built payloads. For the Go
example in `premium/feature-plugins/firewall-hit-log`, run the following in that project directory
with an absolute, empty `STAGE`, then pass `"$STAGE"` to the normal package checks and signing steps.

```sh
cp plugin.yaml "${STAGE:?}/" || exit 1
for pair in amd64:x86_64 arm64:aarch64 loong64:loongarch64; do
    out="$STAGE/agent/vrouter/${pair#*:}"
    mkdir -p "$out" || exit 1
    GO111MODULE=off CGO_ENABLED=0 GOOS=linux GOARCH="${pair%:*}" \
        go build -trimpath -ldflags='-s -w -buildid=' -o "$out/plugin" ./src/main/go || exit 1
done
```

### Instances of dedicated load balancers (contract 1.9)

An instance of a dedicated load balancer runs the same program as a router. With `loadBalancerInstances: true` under
`vrouter` the package goes to the instances as well, by the rules for routers: at each create, start, reboot and
reconnect, and with the next ping after it was installed, upgraded or uninstalled. The calls, commands and fill-ins
above take the UUID of the instance where they take that of a router. Without the word nothing of a package reaches an
instance, and its hooks are not called for one.

- An instance calls a hook only when the package's part is there. A router calls `onConnected` also without it.
- A UUID with a row in `SlbVmInstanceVO` is an instance's. It serves the load balancers of its group
  (`SlbLoadBalancerVO.slbGroupUuid`).
- `postWithPeer` and `setWithPeer` know pairs of routers only and reach just the instance named. Each instance of a
  dedicated pair gets its own calls of the hooks; to reach both at once, call each instance with the same
  `slbGroupUuid`.
- When a later version of the package leaves the word out, the instances lose it and the routers keep it.
- Uninstall such a package before the platform goes back to contract 1.8: that platform takes nothing off an instance.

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

For a package with `ui/terms.json` add `--ui <release>/zstack_ui.tgz …` to `build` or `check`, once with every release
it is for: the texts it words anew are looked up there.

For a UI-only plugin, put `plugin.yaml` in its own directory and pass the UI project separately. For example,
use `--plugin-dir premium/feature-plugins/cluster-batch-l2` and
`--ui-dir ../zstack-ui-next/packages/products/cloud/feature-plugins/cluster-batch-l2` with the same target WAR
and signing options as above. Without a POM, `build` runs the UI build and skips Maven. If the package already
contains a staged `ui/` directory, use `check` and `pack` without `--ui-dir` to avoid mixing UI builds.

For the example with both parts, the tool runs `mvn clean package` and `pnpm run build`, checks the result against the
plugin contract, then packs and signs it. A class its annotations name counts as a reference too: an annotation type,
and a class or an enum given as an annotation's value, in nested annotations and arrays as well (`jdeps` reports only
the types of the visible annotations); type annotations (on a use of a type) are not read. Without `--key` the package
is unsigned.

The check reads the methods and fields the plugin uses from the classes of each build named with `--platform-war`, so a
package that would fail to link on a build is refused there (`missing-member`, `missing-class`). In the text of a JPQL
query it looks up the entities and the fields behind their aliases (`select vm.name from VmInstanceVO vm`), in a text put
together at run time those of its constant parts. In the Python of the package it looks up what is taken from the modules
of `kvmagent` and `zstacklib`; a name asked for with `hasattr()` or used in a `try` that catches `AttributeError` may be
absent. The queries and the style classes of the built pages it looks up in the page package of the war: a type, a field,
an argument or a fixed value the page server does not know is refused (`ui-query`), and so is a class in a constant
`className` that neither the platform nor a style file of the package has (`ui-style`). A war whose page package does
not list them is named, and they stay unchecked. From the same war the check takes the rules of the installation, in
`WEB-INF/classes/tools/zstackctl-*.tar.gz`, and answers with the sentences of zstack-ctl.

What the platform has but keeps to itself, private or without a modifier, counts as missing. The other way round the
check refuses a class or a lambda of the plugin without a method that a type of the platform asks for (`missing-body`).

Before an upgrade of the platform the installer asks the same rules about every installed plugin: whatever of this, or of
the operations its pages name in `platformActions`, the new platform no longer has stops the upgrade, and so does a
method it newly asks the plugin for, until the plugin has a package that fits, is disabled or uninstalled. A method of
the plugin that the installed platform calls and the new one does not stops it as well: nothing would fail, but what the
plugin does there would no longer be done. A package for both platforms keeps the old method and has the new one of the
same name beside it. A style class is the exception: the page goes on working, a colour or a gap can differ, so it is a
note.
The tool that upgrades a pair of management nodes shows a refusal before its question, on both nodes, but the notes of a
passed check only after `yes`, in the installation of the first node. `zstack-ctl plugin upgrade-check --war <zstack.war
of the new version>` on one node shows them beforehand.

### Names the released plugins use

This is for whoever changes the platform. Customers run packages that were built for an earlier version of it, so what a
package uses has to stay, and a type that a package implements must not ask for more. Each repository has a list of
these names with the plugins that use them, and a test in every merge request looks them up:

| what plugins use of | list | test | run by |
| --- | --- | --- | --- |
| zstack and premium: classes, methods, fields, the fields of entities in queries, the methods that plugins implement, all without a body in a type they implement (`#abstract:`) | `premium/test-premium/src/test/resources/feature-plugin-names.txt` | `FeaturePluginNamesCase` in `JUnitCheckTestSuite` | UnitTest, for a change in zstack too |
| zstack-utility: modules and functions of `kvmagent` and `zstacklib` | `tests/unit/kvmagent/feature-plugin-names.txt` | `tests/unit/kvmagent/test_feature_plugin_names.py` | UtilityUTNest |
| zstack-ui-next: what the page server answers, places for parts of plugins, exports of the page toolkit, style classes | `packages/products/cloud/bff/src/feature-plugin-ui/feature-plugin-names.txt` | `feature-plugin-names.spec.ts` beside it | `cloud-feature-plugin` in `.gitlab/ci/cloud-quality.yml` |

A test that fails says which name is gone or which new method has no body, which plugins that breaks and what to do:

1. Keep the old name beside the new one: the old method calls the new one, the old field gives the value of the new one. A
   style class that no page of the platform uses any more stays with `@source inline("<class>");` in
   `packages/products/cloud/apps/core-shell/src/styles/tailwind.css`. What is public or protected stays so. A new method in
   an interface or an abstract class gets a default body: a plugin that does not have it would fail when the platform
   calls it, in the middle of a flow. When it takes the place of an old method, the old one stays and the default body
   calls it: a plugin has only the old one. Then there is nothing else to do.

   A button, a column, a field of a detail page, a setting or a search field of the Cloud UI has a key that plugins hide
   it or search by. When it gets another one, put both into `renamed` of its list or page in
   `packages/products/cloud/bff/src/ui-config/plugin-places.json`, the former key first and under the name of the list of
   keys it stood in:

   ```
   "Listener": { ..., "actions": [..., "delete.listener"], "renamed": { "actions": { "delete": "delete.listener" } } }
   ```

   The page server, zstack-ctl and the packer then take the former key for the present one. The tests of that file ask
   for it when a key of the pages changes, also when no released plugin uses the key: the packages of customers and
   partners stand in no list. Two packages that add the same search field to a list, one by its former key, are not
   noticed at the installation; the list then shows neither.
2. If that cannot be, take the line out of the list, or add the new method to the `#abstract:` line of its type, in the
   same merge request, for a change in zstack in a linked one of premium. Tell the owner of the plugins, the last author
   of the list. They bring a package that fits before a customer upgrades; without one the upgrade stops, or for a style
   shows a note.

UnitTest starts `JUnitCheckTestSuite` only when `JUnitTestSuite` before it had no failure. A run that fails there has not
looked up the names yet.

The three lists are written once more directly before the merge requests of a release, from the packages that are
released then. Give the command every version of a plugin that a customer has, also the older ones, and the unpacked war
of a build they run on, then copy its three files over the lists:

```
python3 build/feature-plugin/zpkg_tool.py gen-used-names --platform-war <unpacked war> --package <dir>/*.zpkg --out <dir>
```

The head of a list names the packages. The command prints what the platform of that war does not have and leaves it out.
Not listed are libraries of others, and the settings, menus and icons of the platform that a package names. That a name
still does what a plugin expects no list can say. Nor does any check see it when the platform keeps a method and no longer
calls it, or calls it at another moment.

### The plugin contract

A plugin requires the plugin contract of the platform: `requires.contract: ">=1.8"` in `plugin.yaml`, or `">=1.9"` if
it uses something of [What contract 1.9 adds](#what-contract-19-adds); for 1.10 see
[What contract 1.10 adds](#what-contract-110-adds). For a form field next to an input see
[What contract 1.11 adds](#what-contract-111-adds). It installs on any platform whose contract has
the same major and at least that minor (`GET /feature-plugins` shows it as `contractVersion`). A minor version of the
contract only adds to it: a package keeps loading on a platform with a later one.

The kvmagent of a host provides the contract too: a host whose kvmagent is older than the platform's refuses an agent
part that requires more than it provides, until the host is reconnected (see "Hosts that refuse or fail a plugin's
kvmagent part").

Every API of a package stands in `adminOnlyAPIs` unless the package opens it to projects ("Project access"). Such an
API, and a page entry without `requiredApis`, is for the login `admin` and for the platform administrators
(`PlatformAdmin`) who manage all zones. The package declares nothing for it. A platform administrator of certain zones
gets neither.

These administrators work on the admin's account. A check in the package's own code therefore asks for the account,
`AccountConstant.isAdminPermission(msg.getSession())`. `AccountConstant.isAdmin` is true for the login `admin` alone: a
platform administrator would see the entry and be refused behind it. In an interceptor of a platform API the check also
lets the platform administrators of certain zones through, who do not see the entry.

Everybody else who has not entered a project works on the admin's account too, and that check takes them for
administrators. A platform without the rule about a role given without a project ("Project access") lets them call the
APIs that a package opens to projects. A package with such APIs therefore refuses in them a caller on the admin's account
who does not manage all zones, or limits an organization operator to the organization that they lead. Whoever manages all
zones has the attributes `__IAM2PlatformAdmin__` (formerly `__PlatformAdmin__`) and `__PlatformAdminRelatedZone__` =
`ALL_ZONES` in `IAM2VirtualIDAttributeVO`; the login `admin` has no row there.

A page remote (`ui/remote/`) runs on the React of the Cloud UI that serves it. Build it in the
zstack-ui-next tree of the release it is for (React 19 on 5.7.0). `zpkg_tool.py check` and zstack-ctl refuse a remote
that bundles React 18 (`ui-shared: remote built for React 18`): it would install and then fail in the browser on a
React 19 shell. The shell gives the remote its React ("Public page toolkit v1").

`RESTFacade.createRestTemplate(...)` is not for a package: it gives a class of the platform that is not in the contract,
and the packer refuses the call also when its result is taken as a `RestTemplate`. Make one of your own,
`new RestTemplate(new SimpleClientHttpRequestFactory())`, and set both timeouts of its factory.

**Named checks.** A management-node plugin declares a Spring bean implementing
`org.zstack.header.plugin.contract.CheckDecider` with the exact id of a platform check. Unknown ids and a
second provider of the same check fail to load. The platform passes a read-only string map to `decide`.
Return `DEFAULT` to apply the platform check, `ALLOW` to waive just that check or `DENY` to reject the
operation. An exception, null answer or timeout (five seconds including queue time) stops the operation.
No provider means the original check runs. A late answer from an unloaded provider cannot waive a check.

The first id, `slb.cidrOverlap`, applies when creating an SLB group with backend networks. The map has
`managementL3Uuid`, `frontL3Uuid` and `backendL3Uuids` (comma-separated UUIDs). The example in
`premium/feature-plugins/slb-cidr-overlap` returns `ALLOW` for all such creates.
This waives the three IPv4 CIDR comparisons between management, front and backend networks. It does not
change permissions, network type or VPC checks, or attaching a network later. Unloading restores the
comparisons for subsequent requests without changing existing groups. Overlap may still affect routing.

The id `vm.ownerChange.securityGroupPermission` applies to the initial administrator transferring
an already protected VM owned by that administrator. The only input is `targetAccountType`.
The example in `premium/feature-plugins/vm-owner-protection` allows `Normal` and `ThirdParty` accounts.
The platform always checks each existing binding. Only administrator-owned groups hidden from the
target can be retained by this decision. A grant to a different account stays with that account.
The target gains no new right to list, edit or reuse those groups. No grant or binding is written.
Missing groups and inaccessible groups owned by other tenants still block the transfer. Internal
transfers without a verified administrator session use the original checks. Unloading restores the
checks for future requests and does not reverse completed transfers.

**Refusals a package may lift (contract 1.9).** *Reserved, see [Contents](#contents).* The platform asks for these ids
only when its own check has refused already. `ALLOW` lifts this one refusal. With any other answer, an exception or no
answer in five seconds the user reads the refusal of the platform, the same as without a package.

| Id | The platform refuses | Map |
| --- | --- | --- |
| `drs.storageType` | 动态资源调度 of a cluster with a storage other than Ceph, SharedBlock and external ones | `clusterUuid`, `storageTypes` (all types of the cluster, comma-separated) |
| `drs.cpuModel` | 动态资源调度 of a cluster whose hosts have different CPU models | `clusterUuid`, `cpuModels` (one model per line) |
| `portForwarding.multipleVips` | a port forwarding rule for a VM that has rules of another VIP | `vipUuid`, `vmNicUuid`, `vmUuid` (null when the NIC has no VM) |
| `localStorage.liveMigrate.guestPlatform` | the live migration of a VM on local storage whose platform is not Linux | `vmUuid`, `platform` |
| `host.portDown` | a host on which a port of the VM's networks is down, while 业务网卡状态 is on in 高可用策略 | `hostUuid`, `interfaces` (the ports that are down or missing, it can be empty) and `l3NetworkUuids`, both comma-separated, `vmUuid` (null before the VM exists) |

```xml
<bean id="drs.cpuModel" class="org.zstack.plugin.sample.SameBaseline"/>
```

```java
public class SameBaseline implements CheckDecider {
    public Decision decide(Map<String, String> facts) {
        return baselines.has(facts.get("clusterUuid")) ? Decision.ALLOW : Decision.DEFAULT;
    }
}
```

The other checks of the operation stay as they are:

- The `drs` checks are made when the page asks for a cluster, when 动态资源调度 is created and before each of its runs, so they
  refuse the next run after the uninstall. Each migration is checked as before.
- `portForwarding.multipleVips` is asked when a rule is created for a NIC and when it is attached to one, and once for
  the list of NICs a rule can be attached to, with `vmNicUuid` and `vmUuid` null: `ALLOW` leaves the VMs with rules of
  another VIP in that list. It never has a NIC with a rule for the same private port and protocol: a package that wants
  two such rules creates or attaches the second itself, which works when neither has an `allowedCidr`. Rules that exist
  work on after the uninstall.
- A VM with data volumes on local storage or with an ISO still does not migrate, nor does any while the setting
  `liveMigrationWithStorage.allow` is off. The platform has never moved another guest than Linux in this way, so try it
  on real hosts with the systems you allow.
- `host.portDown` is asked for each such host whenever a host is chosen, so answer from memory: after five seconds no
  further host is asked about. It does not keep the agent from stopping highly available VMs on that port, see [Ports
  that carry no business network](#ports-that-carry-no-business-network-contract-19).

A UI part can contain just translations. Declare only `ui.i18n` with the value
`ui/locale/` and ship locale files such as `zh-CN.json` and `en-US.json` in that folder.
Both primary languages are required. A route, slot, menu or other UI asset still requires a
remote manifest. This uses the same UI index and translation loader as a plugin with pages.

**Texts of the platform.** A package can give texts of the Cloud pages and of the built-in events other
words. Declare `ui.terms: ui/terms.json`. The file can be the whole UI part, then it needs no locale files, or stand
beside pages.

```json
{
  "texts": {
    "enterprise.management": {"zh-CN": "企业管理", "en-US": "Enterprise Management"}
  },
  "events": [{
    "namespace": "ZStack/Host",
    "name": "HostProcessPhysicalMemoryUsageAbnormal",
    "labels": {"Name": "zstack-kvmagent"},
    "title": {"zh-CN": "…", "en-US": "…"},
    "cause": {"zh-CN": "…", "en-US": "…"},
    "solution": {"zh-CN": "…", "en-US": "…"}
  }]
}
```

- `texts` names a text by its key in the locale files of the Cloud pages. Every text needs `zh-CN` and `en-US`; other
  languages of the platform may follow. In a language without a text the platform's own stays.
- A text keeps the placeholders of the platform's one, such as `{count}` and `<link>`. zstack-ctl looks the keys and the
  placeholders up in the installed Cloud UI and refuses the package when they differ. `zpkg_tool.py` does the same with
  the releases `--ui` names, and says so when it did not. The keys are in the archive of a release, in
  `node_modules/.pnpm/@zstack+i18n*/node_modules/@zstack/i18n/src/zstack/cloud/locale/<language>.json`.
- A later release can lose a text or change its placeholders. The pages then show the platform's own, and the log of the
  page server names the package and the key.
- `events` names a built-in event by its namespace and name. With `labels` the texts stand only for events with these
  label values; of several entries that fit, the one with the most labels counts. Title, cause and solution are all
  needed.
- The pages and the files they export show the new texts; an exported list of alarm messages keeps the platform's title
  of an event. Stored events, texts the management node writes and the pages of other products stay as they are.
- Before the login only `project.login` and `enterprise.management` change. Everybody can read these two: put nothing
  private there. They are plain labels of up to 48 characters: letters, digits, spaces, parentheses, `-` and `_`.
- One package holds a text or an event. The installation of a second one that names it is refused.
- The texts leave with the package. Pages take a change up as they do for any other package part.

The examples are `premium/feature-plugins/enterprise-terminology` (texts alone) and
`premium/feature-plugins/kvm-agent-memory` (the texts of one event).

The checker refuses references outside the contract (`contract-reference`) and classes the platform can only register
at startup (`contract-startup-registration`). The platform registers `@TagDefinition`, `@Inventory`, query APIs and
the resources and long jobs a package declares at load, as described below. Generate the contract
class list for each checked WAR with `zpkg_tool.py gen-contract-list --platform-lib <war>/WEB-INF/lib [--out FILE]`.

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
`*ExtensionPoint` interface are listed only once a line admits the interface. Only a nested class with a line of its
own (`VmInstanceSpec$ImageSpec`) is open without its outer class. The platform services and the
extension interfaces whose implementations in a plugin the platform calls are listed by hand in
`contract-services.txt`. A pattern there with `*` never admits an interface named `*ExtensionPoint`, only a line
naming it does. The `!` lines apply when a package is checked, not to the list `gen-contract-list` prints: a
class it prints may still be taken off (`KVMAgentCommands$StartVmCmd`). Third-party libraries the platform bundles but
the services file does not name are refused: a plugin carries its own copy. `org.springframework.*` is admitted whole, so a
bean looked up through `ApplicationContext.getBean`, like a class reached by reflection, is a way around the list
the check cannot see.

The types in the methods of an open class are in the contract too: a plugin can read the data every open
message and inventory carries (`HostNUMANode` in `GetHostNumaTopologyReply`), set it (`VmInstanceDeletionPolicy` in
`DestroyVmInstanceMsg`) and use what the services take and return (`Q.New` of several entities, `CloudBus.send` with a
limit of messages at a time, `ThreadFacade.singleFlightSubmit`, which is reserved). What stays closed is closed on
purpose: interceptors and hooks that would outlive the plugin, registries of types, `VmInstanceSpec`, and the quota
classes, for which `ResourceQuota` stands.

From contract 1.9 a plugin can use `VmInstanceSpec.ImageSpec`, the image in the messages that bring a template or an ISO
to a primary storage:

```java
VmInstanceSpec.ImageSpec template = new VmInstanceSpec.ImageSpec();
template.setInventory(ImageInventory.valueOf(image));
template.setSelectedBackupStorage(ImageBackupStorageRefInventory.valueOf(copy)); // the copy to take it from
DownloadVolumeTemplateToPrimaryStorageMsg msg = new DownloadVolumeTemplateToPrimaryStorageMsg();
msg.setPrimaryStorageUuid(storageUuid);
msg.setHostUuid(hostUuid);
msg.setTemplateSpec(template);
bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, storageUuid);
```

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
does not), and for a moment after a policy is first set. The constant is a compile-time
constant, so a plugin's package carries the name itself and the packer's reference check does not see this
dependency. Read it through `Q` (JPA), not plain SQL: the value may be encrypted at rest.

### What contract 1.11 adds

A `form.field` may specify `afterField` to appear immediately after a field on the page.
For example, a note about the selected image can declare `"resource": "CreateVmInstance", "afterField": "image"`.
Declare `requires.contract: ">=1.11"` in the package when using this option.

| Form | Supported values of `afterField` |
| --- | --- |
| `CreateImage` | `virtio` |
| `CreateVmInstance` (standard and quick) | `image`, `rootDisk` (offering or custom size) |
| `CloneVmInstance` | `name` |

The installer checks the form and field together. If the form hides the target or the page has no such position,
the component stays in the usual place alongside fields that omit the option. It renders once. The page collects
tags, confirmation lines and the result listener in the same order as before.
On the form of a new VM, switching between an offering and custom values remounts the component, and so does
clearing the image for `rootDisk`: derive what it shows from its props and keep no state in it.

Without any change of a package, a platform with 1.11 asks the host filters again where they leave no host for a VM, see
"When no host is left" in [Host candidates](#host-candidates). A page request without an answer of the platform
has the text of the platform's own pages as its `message` there, not the browser's, and a GET that the package's own API
refuses with `Platform.operr` fails with the reason, where it read an empty list before, see
[Plugin pages call the management node](#plugin-pages-call-the-management-node).

### What contract 1.10 adds

Nothing changes for earlier packages. A platform with contract 1.8 or 1.9 ignores what a package declares of these: it
still loads there, and works as before. A package that is of no use without it declares `>=1.10`, and so does one that
calls `hostVersions`, which is not there before.

| Added | See |
|---|---|
| the buttons a package adds to the rows of a list, in 更多操作 of the object's own page too | "Buttons in the header of a page" in [Page slots](#page-slots) |
| the platform's own order of the host preferences, by their kind | [Soft host preference](#soft-host-preference) |
| a host filter without whose answer no host is used | "A filter that must answer" in [Host candidates](#host-candidates) |
| 停用 shows what still uses the plugin | "What still uses it" in [Disable and enable](#disable-and-enable) |
| which version of a plugin each host runs, on the page and for the plugin | [A plugin asks where it does not run](#a-plugin-asks-where-it-does-not-run) |

What a package gains, and when to require it:

Without any change, on a platform with 1.10:

- The buttons a package adds to the rows of a list are also in 更多操作 of the object's own page.
- The page 插件和模块 shows which version each host runs, for a package with a part for hosts.
- 停用 lists the objects that keep the package from being uninstalled (`lifecycle.inUseQueries`).

With a small addition; the package still installs on 1.8 and 1.9, which ignore it:

- `mustAnswer()`: no VM is created, started by hand, cloned or migrated without the filter's answer.
- `kind()`: a host preference for a place comes before one for the load, whatever the packages are called.
- `lifecycle.usedBy`, or a `type` at each uninstall check: 停用 says what kind of object still uses it.

Require `>=1.10` only if the package calls `hostVersions`, or is of no use without one of these. It then no longer
installs on 1.8 or 1.9.

### What contract 1.9 adds

Nothing changes for earlier packages. A package that uses one of these requires `>=1.9`; the packer and the installation
say so otherwise, and a platform with contract 1.8 refuses the package.

| Added | See |
|---|---|
| the ports of a host whose loss does not count for its high availability | [Ports that carry no business network](#ports-that-carry-no-business-network-contract-19) |
| a tab on the settings page 高可用策略 | "A page without an object" in [Page slots](#page-slots) |
| bytes in both directions between a page and the plugin's part on a host | [Bytes between a browser and a host](#bytes-between-a-browser-and-a-host-contract-19) |
| another certificate for an HTTPS listener in one step | [Another certificate for a listener](#another-certificate-for-a-listener-contract-19) |
| the router part on the instances of dedicated load balancers | [Instances of dedicated load balancers](#instances-of-dedicated-load-balancers-contract-19) |
| a search field of the object that the rows of a list belong to, such as the address of a load balancer | "Search fields of a related object" in [Selecting native controls](#selecting-native-controls) |
| a card on the administrator's monitor screen and on the inspection page | "Cards of the other pages" in [Page slots](#page-slots) |
| 动态资源调度 of a cluster with another storage type or with different CPU models | "Refusals a package may lift" in [The plugin contract](#the-plugin-contract) |
| port forwarding rules of several VIPs for one VM; live migration of other guests than Linux on local storage; a start on a host with a port that is down | the same |
| a check before a scheduled job runs, before a snapshot is deleted and before a deleted VM or data volume goes for good | [Operation checks](#operation-checks) |
| guest systems in the lists for images and VMs | [More guest systems](#more-guest-systems-contract-19) |
| other words for an error of the platform | [Other words for an error of the platform](#other-words-for-an-error-of-the-platform-contract-19) |
| the image in the messages that bring a template or an ISO to a primary storage | `VmInstanceSpec.ImageSpec` in [The plugin contract](#the-plugin-contract) |
| commands on a server that has no agent part, such as an image server | [Commands on a server over SSH](#commands-on-a-server-over-ssh-contract-19) |
| a page that deletes the value one resource has of its own for a declared setting | "Deleting the value again" in [Plugin pages call the management node](#plugin-pages-call-the-management-node) |
| a field, a column or a setting of the platform that a package hides, for everybody or for users only | "Hiding a field, a column or a setting" in [Selecting native controls](#selecting-native-controls) |
| a field of a command to the hosts, such as the port of a VXLAN network, that a before hook changes | [Agent command hooks](#agent-command-hooks) |
| MX, NAPTR and CAA records and TXT records with blanks in the DNS of a cloud router | [Router plugins](#router-plugins) |
| server options for one port of a server in the haproxy lines of a cloud router | [Router plugins](#router-plugins) |
| a client kept on one server, and limits per client, in the haproxy lines of a cloud router | [Router plugins](#router-plugins) |
| the running services of a cloud router and the end of their logs, for the program on the router | [Router plugins](#router-plugins) |
| 动态资源调度 asks the host filters, those of earlier packages too, before it picks a host for a VM | [Host candidates](#host-candidates) |

What a package gives or asks a router while it runs is not in the package for the packer to see. A router of contract 1.8
refuses such a line, so the package has to say `>=1.9` itself.

### What contract 1.8 changes for earlier packages

A package that uses one of these is built again and declares `requires.contract: ">=1.8"`. The packer and the management
node refuse it otherwise, naming the interface.

| Earlier form | Contract 1.8 |
| --- | --- |
| `HostCandidateFilter`: a reason is a text | a reason is an `ErrorCode` ("Host candidates") |
| `HostCandidatePreference.prefer` without `cpuNum` | the form with `cpuNum` alone ("Soft host preference") |
| `OperationCheck`: the refusal is a text | the refusal is an `ErrorCode` ("Operation checks") |
| `VmMigrationCheck` | `OperationCheck` under the name `vm.migrate` ("Operation checks") |
| `DeclaredDefault$KvmAgentMemory`, `$ByteThresholds` | `DeclaredDefault` for settings of any kind ("Another default for settings of the platform") |
| `LoginResultHook` | `AuditRecordHook`, whose record has the `loginType` ("Peer changes and saved audits") |
| `ListenerBackendPolicy` | `RouterFillIns` ("Router plugins") |
| `NetworkLinkHealthPolicy` | `VmHealthCheck`, whose context has the links ("Ill VMs") |
| `applicability.hostOs` with `arch` | `applicability.hosts` ("Limit a plugin to tested KVM hosts") |
| `list.exportColumn` | `list.column` with `"export": true` ("Columns of a list") |
| `form.requiredField` | `form.field` with `"required": true` ("Page slots") |
| `monitor.widget` | `dashboard.card` on `Tenant` with the module `count` ("Cards that count") |
| texts `<id>.term.*` in the locale files | `ui/terms.json` ("The plugin contract") |
| `sso.landingProject` in `ui/defaults.json` | `iam2.uniqueContext` ("Entry into the only project or zone") |
| `lifecycle.inUse` | `lifecycle.inUseQueries` ("Uninstall, upgrade and the plugin's data") |
| `sdk.register_nic_xml_contributor` of the agent part, which the packer does not check: its load fails | `sdk.register_vm_xml_contributor` for the operations `attach_nic` and `update_nic` ("VM definition and host facts") |
| `useFeaturePluginQuery`, `useFeaturePluginAction` and `useFeaturePluginRead` from `@zstack/design-biz-cloud`, as packages before contract 1.7 have it, which the packer does not check: its pages show 页面加载失败 | the same from `@zstack/design-biz-cloud/feature-plugin-v1` ("Public page toolkit v1") |

The packer and `zstack-ctl` name the form to declare instead. An installed package with one of the page forms stays
installed and keeps its server part, the page leaves that part out until the new package is there. A
`lifecycle.inUse` in an installed package is ignored.

A package that uses none of them stays as it is.

### Entry into the only project or zone

A user of an enterprise login chooses a project or a zone after signing in. A package that declares
`ui.defaults: ui/defaults.json` under `ui`, and nothing else there, lets the page enter by itself when there is only one
choice. The file names what counts, `project`, `zone` or both:

```json
{"iam2.uniqueContext": ["project", "zone"]}
```

The page server reads the memberships and roles of the signed-in user; no package and no address supplies a project. The
page enters only when the user has exactly one usable project or zone (enabled, not expired, with an enabled role), asks
once more before it enters, and leaves the choice to the user after the first click, after a failed read and after a
refused entry. An address that names a project or a zone enters that one only when it is among the user's choices. Two
packages with this declaration cancel each other. The uninstall brings the page of choices back at the next login.

### Project access

A plugin can grant an IAM2 project user access to a specific operation. Keep existing admin operations
in `adminOnlyAPIs`. Use three separate checks for a project operation.

1. **Who may call the API?** Declare a named permission and a predefined role in the package's
   `RBACDescription`. For plugin `trial`, annotate its own API class with `@Action(category = "trial", names = {"read"})`.
   The permission takes class literals. Declare each tenant API in one permission and include that permission
   in at least one role. Use a unique 32-character lowercase hexadecimal role UUID stable across versions.

   ```java
   public void permissions() {
       permissionBuilder().name("trial.read").normalAPIs(APIReadMsg.class).build();
   }

   public void roles() {
       roleBuilder().uuid("12345678901234567890123456789012")
               .name("trial.reader").permissionsByName("trial.read").build();
   }
   ```

   After installation, assign the role to a user or group **in the target project**. A role given without a project
   counts for an organization operator only. A copied action or wildcard in an ordinary role cannot grant this API. A
   matching deny still wins. The management node
   checks the loaded class, license status and role source. Use `GetIAM2VirtualIDAPIPermission` for the
   current project user. Legacy account permission checks keep the admin restriction.

   The pages show the name of the role as it is, `predefined: trial.reader`: say in the usage text of the package which
   role it is, who gives it and on which page. The name and the APIs of an installed role stay the same in every later
   version. A package cannot be uninstalled while anybody has its role, so the text also says how to take it away.

2. **Which records can they see?** For an `@AutoQuery` operation, map the inventory to a resource of the plugin with
   an owner ("Plugin resource types", "Open to projects"). Set the account from the authenticated
   session before `DatabaseFacade.persist`. Use the platform query path with the session so list and count receive
   the same owner filter. For direct references declare the entity on each UUID field, for example
   `@APIParam(resourceType = TrialRecordVO.class, checkAccount = true)`. The checker requires a reference
   matching the current owner, exact entity type and UUID, including on synchronous reads. Use the platform
   deletion APIs to remove ownership rows. Rows in a plain table have no owner that the platform knows: a query API over
   them stays with administrators, and any other API that is open checks the account itself. Custom SQL, untyped
   parameters and calls to other services still require explicit resource authorization. This contract provides no
   tenant sharing of plugin rows.

   A parameter that names an object of the platform, such as `@APIParam(resourceType = VmInstanceVO.class)`, is checked
   too: the call is refused unless the account owns the object or has it shared, on a
   read as well. A list is refused as a whole. `noOwnerCheck = true` leaves a parameter out; the plugin then answers for
   the access itself. Not checked are types without an owner, such as an account, and those every account may read, such
   as a zone, a host, an L2 network or a primary storage. An administrator is not checked.

3. **Which page may open?** Add `requiredApis` to each project route or slot. For example, an entry in
   `ui/routes.json` for a remote exposing `./Records` could be

   ```json
   [{"path":"/plugin/trial/records","module":"./Records","requiredApis":["org.zstack.plugin.trial.APIReadMsg"]}]
   ```

   The Cloud BFF requires every listed API to be allowed and identified as belonging to this package.
   Menus inherit their route. Missing declarations keep that entry for administrators
   ([The plugin contract](#the-plugin-contract) says which). Hiding a page cannot
   authorize requests. Recheck API access on each request even if a previously opened page is visible.

   A slot of the kinds `detail.tab`, `detail.field`, `list.column`, `dashboard.card`, `form.field`, `list.toolbar`,
   `list.action`, `list.filter` and `console.action` may declare `"requiredApis": []`: the part calls no interface of
   the plugin, and every signed-in user who can open the page sees it. Two entries cannot: a `list.action` that opens a
   page of the plugin, because a page opens through a role, and a `list.column` with texts of the plugin's server part,
   because the platform reads them through the plugin's interface. The part may take input, in a form report it like any
   other field, and read the platform in the session of the user (`useFeaturePluginListQuery`,
   `useFeaturePluginListRead`, `useFeaturePluginAccount`). The packer refuses the package if this part takes
   `useFeaturePluginQuery`, `useFeaturePluginRead` or `FeaturePluginResourceFilter`, which can call the plugin's own
   interface; `useFeaturePluginAction` and `useFeaturePluginImageUpload` need `platformActions` beside the empty list
   ("Calling operations of the platform"). Other parts of the same package may take them: the packer reads the scripts the
   remote loads for each part, and one that several parts load, or that none of them has for itself, counts for all of
   these, as a name does that only `mf-stats.json` gives. So keep a part for everybody and one that calls the interface in
   modules that do not import each other, and what both import free of these functions. The packer cannot find a
   hand-written `fetch`: such a request runs in the user's own session and the platform's permission check decides. Do not
   combine the empty list with `resourceConfigs`.

   To restrict an entry to specific IAM2 identities, add `iam2Identities` on that route or slot
   alongside `requiredApis`. Use one or both of `ProjectNormalUser` and `OrganizationOperator`,
   without duplicates. `ProjectNormalUser` stands for every user of a project; the project's
   leader and managers get plugin entries like a member, by the plugin role they hold in that project.
   For example, a route with `"iam2Identities":["OrganizationOperator"]`
   is hidden from admins and project users. Its menu inherits that restriction. Do not combine
   this field with `resourceConfigs`. Without it the entry is there for everyone the other rules admit.

   An organization operator still needs an explicit grant to the plugin API on the system account.
   The backend identifies the owner for the caller's own IAM2 identity only after checking the grant.
   Scope all results in the plugin service using the authenticated session. Organization membership
   alone gives no plugin permission.

Test two projects with different owners, group and direct assignments, revocation in the same session,
a failed package switch and an unload. Remove assignments before uninstall. The installer refuses to
silently replace or omit an installed role's policy. Rehearse rollback before changing a deployed grant.
`zstack-ctl plugin uninstall <id> --rollback` keeps the role and its assignments: it grants nothing until the package
is installed again, and goes when that is uninstalled.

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

### Peer changes and saved audits

Register a Spring bean implementing either interface in
`org.zstack.header.plugin.contract`. No extension declaration is needed. Both use the asynchronous per-bean queue
described above (1,000 running or waiting, warning at 60 seconds). They provide best-effort local notification.
A callback can run before component start or overlap stop. On unload, queued calls are skipped. A component that
uses resources released at stop must synchronize with callbacks already running. Keep a recovery path for missed
or repeated events, see [Operations done while the plugin was away](#operations-done-while-the-plugin-was-away).

* `ManagementNodeChangeHook.nodeJoin(uuid)` and `nodeLeft(uuid)` report changes to peers in the local management
  node ring. Local startup and shutdown still use the component lifecycle. Check current ownership and peer
  liveness again before claiming work. A later change may already have superseded the event.
* `AuditRecordHook.saved(record)` reports one committed AuditsVO row on the writing management node. The current
  database driver calls it after the independent persist transaction returns. The outer operation can itself fail. A
  request may have several rows, so use the row ID to distinguish them. Only persisted audits are eligible. The record
  includes time, API, request UUID, outcome, acting session account and operator UUIDs, resource type and UUID.
  It has the operator's name, client address, kind of browser, start time, resource name, the `loginType` of a login
  and, for a failed login only, the reason. Identity fields may be absent, for example on
  failed login, where the operator's name is what was typed. A deleted resource often has no name left. Do not take
  the client address as proof: a direct API client can state any. The session account can be a project backing account
  or a placeholder. It does not establish project identity, resource ownership or permission to forward data. This
  hook sees metadata across accounts. Use only in trusted plugins. It supplies no request or response body, session ID
  or error text of anything but a login. Reliable forwarding needs a separate recovery mechanism and recipient
  authorization.

For example, this bean notices the failed logins:

```java
public class FailedLogins implements AuditRecordHook {
    public void saved(Record record) {
        if (record.loginType != null && !record.success) { // null for everything but a login
            remember(record.operatorName, record.loginType, record.failureReason);
        }
    }
}
```

### Committed resource changes

*Reserved, see [Contents](#contents).*

Register a Spring bean implementing `org.zstack.header.plugin.contract.ResourceChangeHook` and return the exact
platform resource class names from `resourceTypes()`, for example `Collections.singletonList("IAM2VirtualIDVO")`.
The platform resolves these once at load. Empty, unknown, ambiguous and non-resource subscriptions fail the
load. A subscription to one entity does not subscribe to subclasses.

`changed(resourceType, resourceUuid, change)` runs on the writing node, on the same kind of bounded queue as
the notifications above. Calls carry only identifiers and `CREATE`, `UPDATE` or `DELETE`. A plugin can observe a
user created by an internal synchronization job even when no per-user API event exists. Re-read current state
and make the response idempotent. A committed insert can precede the rest of the job, its relationships or a
later compensation. A prerequisite such as the project or the user's directory link may still be missing.

The notifier observes JPA lifecycle callbacks, DatabaseFacade removals (including soft deletion) and joined
entity updates/deletes through the platform's Hibernate bulk ID strategy. It reuses the IDs already selected
by Hibernate. It requires an active Spring transaction with synchronization. Within a transaction repeated
changes of the same resource coalesce, an insert followed by an update stays a create, and an insert followed
by removal disappears. Rollback sends nothing. A bulk removal can include a requested ID already absent.
Direct native SQL, database cascades and changes to unrelated join tables have no such callback. Use canonical
events for domain outcomes and a separate reconciliation path where loss of a notification matters.

### Platform events

A plugin hears the platform's events through `org.zstack.core.cloudbus.EventFacade`: the paths are the constants of
the `*CanonicalEvents` classes (`VmCanonicalEvents.VM_FULL_STATE_CHANGED_PATH`), and the data an event carries is the
class nested beside its path (`VmCanonicalEvents.VmStateChangedData`), both in the contract with the callback
types `EventCallback`, `AutoOffEventCallback`, `EventRunnable` and `AbstractEventFacadeCallback`. `on(path, callback)`
hears the events of every management node, this one included; `onLocal(path, callback)` only those fired on this
node. A callback subscribed while the node runs is called from the next event on, and `off(callback)` takes it off
(an event already being handed out may still reach it once). A plugin subscribes when it starts and must call `off`
for each of its callbacks in its `stop()`: the platform does not take a plugin's callbacks off at unload, and one left
subscribed keeps the plugin's classes loaded and is still called after the unload. Each call runs on a thread of the
platform's pool, one per event, so calls can overlap; a callback must return quickly (long work is the plugin's own
task).

Events of its own a plugin adds to a namespace of the platform with a bean of
`org.zstack.zwatch.namespace.NamespaceEventExtensionPoint`, and the alarm page lists them with the platform's: each is
an `EventFamily` collected from a path the plugin fires (`onCanonicalEvent`; one collected from messages or tasks is
refused), named in both languages by a line `<namespace>/<event>: <name>` in `classes/zwatch/<id>.zwatch_i18n_cn` and
`classes/zwatch/<id>.zwatch_i18n_en`. The node that manages an alarm sends it, and one that has not loaded the plugin yet
does not hear the event. A running node may load the plugin up to a minute after this one: what is told only once is
fired two minutes after `managementNodeReady()` at the earliest.

### Operations done while the plugin was away

A hook or a callback is told only while its plugin runs. What was done while the plugin was disabled, in the moment
between two versions, or still waited in the queue of a node that stopped, is not told later. Take the first way that
fits:

1. The present state shows it, for example a size, a setting or `createDate`: look at it in `managementNodeReady()` and
   from time to time.
2. It comes with an option or a setting of the plugin: write it down in the interceptor, before the call runs, and look
   later how the call ended (`guest-partition-grow`).
3. The plugin has to know when something was done to its objects: ask `AuditsVO` by `resourceUuid`, which has an index
   (`vm-lifetime-retire`).
4. The plugin needs every call: read `AuditsVO` by `id` from a place in a table of its own (`log-export`). Begin at
   `max(id)`, read at most 1,000 rows at a time, and move the place when they are done, only from where this node read
   it: if no row changed, the other node was faster.

A row can come twice, its `id` is the key. Rows older than the platform keeps (365 days unless changed) are gone, and
after a long pause it may be too late to act: look at `createTime`. A row does not prove that something changed: look
at `success`. There is no row for a call answered by a reply, except login and logout, for the APIs in
`AuditConstants.API_AUDIT_BLOCK_LIST`, for what the platform does without a call (a scaling group, a synchronization),
and for a call whose node stopped before its end. `operatorAccountUuid` is the user, not the account or the project:
never send such a row to a project. If `resourceType` contains `Session`, `resourceUuid` is a login: never pass it on,
and do not read the dumps.

### Agent command hooks

A plugin's kvmagent part calls `sdk.register_before_command(plugin_id, uri, fn, timeout=30)` to run `fn(cmd)` before
the agent's handler of a command, and `sdk.register_after_command(plugin_id, uri, fn, timeout=30)` to run
`fn(cmd, rsp)` after it; `cmd` and `rsp` are copies of the command's body and the handler's reply (None when not
JSON). A hook is matched by `uri` exactly as the agent registered its handler. Hooks of one uri run in the order
they were registered, each in a thread of its own for at most `timeout` seconds (default 30, 1 to 300; another value
is refused when registering). A before hook that raises, exits or runs past its timeout fails the command with an
error naming the plugin, and the handler does not run: a plugin that wants to refuse a command does it here. An after
hook never changes the reply, whatever becomes of it: the command is done by then, and a failure reported for it would
make the platform undo or repeat what has happened. When it raises, exits or runs past its timeout, the agent's log has
a warning naming the plugin. A hook's thread that runs past its timeout cannot be stopped and is left running. A
plugin's hooks go with it when it is unloaded.

Hooks apply to the agent's sync and async commands; a raw uri (`register_raw_uri`) is not hooked. After hooks run
only when the handler replies: a handler that raises fails the command as before, and no after hook runs. A hook
runs outside the handler's own locks: before hooks before the handler takes them, after hooks once it has released
them. At unload the plugin's `stop()` runs first and its uris and hooks are dropped after it, so its hooks can still
run while `stop()` runs.

From contract 1.9 on a before hook can change these fields of a command:

| Command | Field | What it is |
| --- | --- | --- |
| `/network/l2vxlan/createbridge` | `dstport` | the port of a VXLAN network |
| `/network/l2vxlan/createbridges` | `bridgeCmds.dstport` | the same for several networks |
| `/storagedevice/iscsi/login` | `iscsiTargets` | the targets a host logs in to; without it all that the server offers |
| `/vm/configsync/ports` | `portsConfig` | the network settings written into a guest |
| `/vm/volume/takecbtbackup`, `/vm/volume/exportnbdvolumes` | `volumeInfos.nbdServer` | the address a backup program reads the volumes from |

The package names the fields in `plugin.yaml` and where it registers the hook. A field in a list, as `dstport` in
`bridgeCmds`, stands for the field of every element:

```yaml
kvmagent:
  plugins: agent/kvmagent/
  commandFields:
    /network/l2vxlan/createbridges: [bridgeCmds.dstport]
```

```python
    def start(self):
        sdk.register_before_command(ID, '/network/l2vxlan/createbridges', self.before, fields=['bridgeCmds.dstport'])

    def before(self, cmd):
        for bridge in cmd.bridgeCmds:
            bridge.dstport = 4789
```

The handler and the hooks after this one get the command with the new values; whatever else `before` sets in `cmd` is
dropped. A hook that fails changes nothing, the command fails as above. The agent's log names the plugin and the fields
it changed, never the values. The management node is not told: its log shows the command as it was sent, and a host
runs it so while the plugin is not loaded there, also for a moment at an upgrade.

The port of a VXLAN network needs more than the field. A host gets `createbridges` when it is connected and
`createbridge` when a VM starts there or moves there, so hook both. It keeps a VXLAN interface that it has, with its
port: the hook has to remove one with another port, the platform then makes it anew and fills in the other hosts. An
uninstall handler (`sdk.register_uninstall_handler`) removes the plugin's interfaces again; `stop()` is not the place,
it also runs at every upgrade of the plugin. Hosts with different ports do not reach each other, so reconnect all hosts
after the installation and after the uninstallation.

The packer refuses a field that is not in the table. The table is `COMMAND_FIELDS` in `zpkg_tool.py`: a field added
there needs no newer platform. One plugin changes a field of a command: the installation refuses a second one, and so
does each host.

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

The contract keeps the following command fields readable by the agent's existing hooks. Read them on
the command received by the callback. It covers the fields below even though the Java command
classes are internal. Fields that carry optional values can be absent or null.

| Agent command | Stable fields used by plugins |
| --- | --- |
| `/vm/start` | `vmInstanceUuid`, `cpuNum`, `memory`, `memorySnapshotPath`. A non-empty path indicates a start from saved memory. |
| `/vm/migrate` | `vmUuid`, `destHostIp` |
| `/vm/increase/cpu`, `/vm/increase/mem` | `vmUuid` and the respective target `cpuNum` or `memorySize` |
| `/securitygroup/applyrules`, `/securitygroup/refreshrulesonhost` | `ruleTOs` for IPv4 and `ip6RuleTOs` for IPv6. Each maps group UUIDs to rule lists. An empty list clears that group's rules for the family. |

A rule exposes `ruleType`, `ipVersion`, `priority`, `protocol`, `srcIpRange`, `dstIpRange`, `dstPortRange`,
`action`, `remoteGroupUuid` and `state`. The security-group-hits package identifies a rule by group, IP
version, rule type and priority. It compares content without reading remote group membership.

VM start stages in order are `root`, `meta`, `cpu`, `memory`, `os`, `sysinfo`, `features`, `devices`, `video`,
`sound`, `nics`, `volumes`, `pm`, `graphic_console` (if enabled), `addons`, `vm_artifact_views`,
`balloon_memory`, `console`, `sec_label`, `controllers`, `folder_sharing` (when supported and requested),
`cdrom` and `usb_redirect` (non-appliance VMs), `qemu_commandline` (additional QMP),
`memory_backing` (when required), then `final`. Use `final` for a decision that depends on the completed
definition. For example, a contributor adding a device feature can return early when
`getattr(cmd, 'memorySnapshotPath', None)` is truthy. A snapshot already taken with the feature may
still require it. Test restore in both directions before rolling out a device policy.

**Device and migration operations (reserved).** A plugin that omits `operation` receives only
the original VM start stages. To handle another operation, register explicitly for that operation.
For example, a plugin can set its own policy for the newly attached disk.

```python
def tune_disk(stage, elements, cmd):
    disk = elements['root']
    driver = disk.find('driver')
    if driver is not None and cmd.volume.volumeUuid in managed_volume_ids:
        apply_disk_policy(driver)

sdk.register_vm_xml_contributor(plugin_id, tune_disk, operation='attach_volume')
```

The plugin supplies `managed_volume_ids` and `apply_disk_policy`. It edits the element in place. The
agent passes the current command for reading. Register once per operation. An exception or timeout
stops the operation before the device change or migration is submitted; what a callback changes after its
timeout is dropped. Contributions are applied in registration order. Unloading discards uncommitted edits
and removes the registration.

| Operation and callback stage | `elements['root']` | When the callback runs |
| --- | --- | --- |
| `attach_volume` | data disk | after native disk address, QoS, serial and cache setup, before live and persistent attach |
| `attach_iso` | CD-ROM disk | before the original CD-ROM address is added and the tray opens |
| `hotplug_pci` | PCI host device | before the temporary XML file is written |
| `attach_usb` | USB host device or redirect device | after port selection on the libvirt attach path |
| `attach_nic` | interface of the NIC | after native QoS setup, before live and persistent attach, also when a VM gets a VF back after its migration |
| `update_nic` | interface of the NIC | after native QoS and MTU setup, before the NIC of the VM is updated |
| `migrate_dest` | destination domain | on the source host after native disk changes, before migration with or without storage |

A read-only callback preserves the original PCI input and libvirt's choice of destination XML. A plugin must
keep device identities, storage references and addresses consistent with the management node. Changing a
disk bus in the XML alone does not update the management node's device records. Libvirt and the target host
still determine which definition changes can be used during live migration.

For `attach_nic` and `update_nic` the record of the NIC in the command is `elements['nic']`, to be
read only. A NIC with two VFs is attached one VF after the other, each with a callback of its own. The start of a VM
is not an `attach_nic`: a contributor without `operation` finds its NICs in the definition from the stage `nics` on,
by their MAC addresses. Detaching a NIC has no callback.

For example, a plugin that keeps chosen NICs of a bridge apart names them with both commands on the management node
("Data for the agent part"):

```java
public class IsolatedNics implements AgentCommandPayload {
    public List<String> paths() {
        return Arrays.asList(KVMConstant.KVM_ATTACH_NIC_PATH, KVMConstant.KVM_UPDATE_NIC_PATH);
    }

    public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
        return Collections.singletonMap("isolated", isolatedNics());
    }
}
```

and adds the element on the host:

```python
def isolate(stage, elements, cmd):
    chosen = (sdk.get_payload(cmd, 'sample') or {}).get('isolated', [])
    interface = elements['root']
    if elements['nic'].uuid in chosen and interface.find('port') is None:
        ElementTree.SubElement(interface, 'port', {'isolated': 'yes'})

for operation in ('attach_nic', 'update_nic'):
    sdk.register_vm_xml_contributor('sample', isolate, operation=operation)
```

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

#### Reading Linux bond members

`sdk.get_bond_members(plugin_id)` returns a fresh snapshot of Linux bonds on the current host.
Only the loaded package can supply its own ID. The caller supplies no filenames or commands.
Each bond maps to its mode and a `members` map keyed by interface name. A member carries
`linkUp`, `aggregatorId`, `actorState` and `partnerState`. Missing readings are null.
An individual unreadable bond maps to null. Failure to enumerate bonds raises an OS error.
Treat a missing method on an older agent as unavailable. The package decides how to display
aggregation from these observations. Reading this snapshot does not start a monitor or alter links.

`sdk.get_numa_topology(plugin_id)` returns the host's NUMA nodes in the same way: each node's `cpus`, `onlineCpus` and
`coreGroups` with its memory `size` and `free` in bytes. A node that disappears meanwhile raises an OS error. The
example is `premium/feature-plugins/numa-advisor`.

#### Ports that carry no business network (contract 1.9)

While 业务网卡状态 is on in 高可用策略, the agent looks at every port and bond of its host. When one stays down, it stops
the highly available VMs on it, so that they start on another host. `sdk.exclude_business_nics(plugin_id, names)` names
the ports of this host that carry no business network, such as a bond for backups:

```python
class BackupPorts(kvmagent.KvmAgent):
    def start(self):
        sdk.exclude_business_nics('sample', ['bond3'])
```

The check leaves them out: no VM is stopped when only such a port is down, and every other port counts as before.

- A name is taken as it is. Of a bond name the bond alone: the VMs are on it, so its members stop no VM when they are
  down, and naming them does not leave out the bond. A name without a port has no effect until the host has one.
- A call replaces the plugin's list, an empty list ends it, and the lists of several plugins add up. Anything but a list
  of names is refused (`ValueError`), and the list before stays.
- A list ends when the plugin is unloaded, and the agent has none after it was restarted or the plugin upgraded. So call
  it in `start()`, with names kept on the host (`sdk.data_dir`), not only when the management node sends them. When a
  list ends while one of its ports is down, the check stops the VMs on this port after its usual time.
- Two things stay as they are. The VMs of a 业务网络组 follow the rule of their group. And while a port is down, the
  platform starts no VM with a NIC on this port on the host, also when the check leaves the port out. A package lifts
  this with `host.portDown` ("Refusals a package may lift" in [The plugin contract](#the-plugin-contract)).

The example is `premium/feature-plugins/ha-nic-exclude`.

### Libvirt events

*Reserved, see [Contents](#contents).*

A plugin's kvmagent part hears a host's libvirt events with `sdk.register_libvirt_event(plugin_id, event_id, fn,
timeout=10)`: `fn` is called with libvirt's callback arguments for `event_id` on a worker thread that the agent's
libvirt event thread waits for at most `timeout` seconds (1 to 60; another value is refused when registering). A
callback that raises or runs past its bound is logged `feature plugin <id>: libvirt event <id> failed: <cause>`
and the next callback runs. A call past its bound cannot be stopped: its thread is left running, and until it ends
the callback is not called again (each event is logged `feature plugin <id>: libvirt event <id> skipped: an
earlier call has not finished`). So a hung callback holds at most one thread of the agent, not one per event. A
plugin's callbacks go with it when it is unloaded. The agent dispatches
`VIR_DOMAIN_EVENT_ID_LIFECYCLE`, `VIR_DOMAIN_EVENT_ID_REBOOT` and `VIR_DOMAIN_EVENT_ID_BLOCK_JOB` (after
the host's own recording step). Where supported by the host and its bindings it also dispatches
`VIR_DOMAIN_EVENT_ID_AGENT_LIFECYCLE` and `VIR_DOMAIN_EVENT_ID_DEVICE_REMOVED`. Each callback gets the
original libvirt arguments including the connection, domain and opaque value. Failure to subscribe to
either optional event leaves the other registrations intact. Registering a callback for an unavailable
event does not make the host emit it.

### State of the agent part

Call `sdk.data_dir('disk-stats')` from the loaded module for a private directory on that host,
`/var/lib/zstack/kvm/feature-plugin-data/disk-stats/`. Keep disposable state such as collection offsets here.
The code directory is replaced on deployment. The private directory survives restarts and upgrades, including a
failed upgrade. Make saved data readable by the previous version for rollback. An uninstall deletes the directory on
the hosts, and so does a disable, which leaves the plugin's data in the database. Do not store user data here.

The host agent runs without a umask. A file written without a mode can be changed by every user of the host (0666, a
directory 0777), and `mkdir(mode=..., parents=True)` gives the mode to the last directory only. Name the mode of each
file and directory that the part creates outside its private directory, which is closed to others (0700):
`os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o644)`.

A plugin can register `sdk.register_uninstall_handler('disk-stats', self.uninstall, timeout=10)` in `start()`.
Before a hot uninstall the loader calls the registered functions without arguments while the plugin is still
loaded, before `stop()` and package removal. An error or timeout blocks that host's cleanup and leaves its files
for retry. Make cleanup idempotent. A timed-out thread can finish later. Neither replacement nor shutdown calls
the handler. A host offline during removal reconciles its directories and packages from the index on reconnect
without executing the removed plugin. Do not rely on this callback to release an external resource. The timeout is
1 to 60 seconds.

Use `sdk.get_logger('disk-stats')` to write to `zstack-kvmagent-disk-stats.log` in the host agent's log
directory. This returns the same private logger for this load. Its `setLevel` affects only that logger.
It uses the agent's task identifier, format and rotation settings (30 MiB, 30 backups). On unload the logger is
disabled and closed. Never log credentials or raw command bodies. `zstack-ctl configured_collect_log` collects the file.

### Reading a running guest and taking the packet-filter lock

*Reserved, see [Contents](#contents): `sdk.query_guest_agent` and `sdk.xtables_lock`.*

- `sdk.domain_xml(vm_uuid, timeout=3)` returns the live XML read with libvirt flags 0. Do not log the XML.
- `sdk.query_guest_agent(vm_uuid, 'guest-get-osinfo', timeout=3)` returns the QEMU guest agent's result.
  Only `guest-ping`, `guest-info`, `guest-get-osinfo`, `guest-get-host-name` and
  `guest-network-get-interfaces` are supported. There are no command arguments and no fallback to a guest shell.
  Each read bounds the caller's wait including VM lookup. A stopped or missing domain fails the read.
- `with sdk.xtables_lock(timeout=2):` acquires the platform's named lock and then its file lock. The timeout
  bounds acquisition only. Keep the work under the lock short. The locks are released even on an exception.

These timeouts accept 1 to 60 seconds. A timeout releases the waiting caller but cannot terminate a worker that
has entered a native call. Use the SDK only on VMs the management node authorized for the plugin operation.

### A call that does not end

A host connect, a router connect, a host allocation and an operation do not wait for a plugin longer than its bound
(30, 10, 5 and 30 seconds, for a scheduled job 5) and then go on without its answer: silence refuses nothing, only a
refusal, a failure or an exception does. What must hold in any case does not belong in these hooks alone. A field a
plugin adds to the start of a VM stays required: without the answer the VM does not start. So does a host filter that
says it must answer ("A filter that must answer" in [Host candidates](#host-candidates)).

The management node's log names each operation that went on this way: `HostConnectHook <bean> of feature plugin <id> for
host[uuid:<uuid>] gave no answer, the operation goes on without it: did not finish in 30 s`. While a call hangs, the
plugin stays `Loaded` and the plugin list marks it as not responding; its `error` reads `<management node>:
HostConnectHook did not finish in 30 s`. The event `FeaturePluginNotResponding` (namespace `ZStack/MN`, labels
`ManagementNodeIP` and `PluginIds`) is sent when a call passes its bound, at most once in ten minutes for a plugin on a
node; the platform brings an alarm for it, "Feature Plugin Not Responding".

A hook that hangs for one VM, host or router is still called for the others. Only while four of its calls hang, all the
places it has, is it not called: a host connect, a router connect, a host allocation and an operation then go on at
once, the start of a VM fails at once with the cause `an earlier call has not finished`.

A hook that works but is slow can pass its bound as well when many calls wait for its four places: with half a second
for each router connect, about 80 routers that connect to one node at once are enough. Ask other systems beforehand, in
a periodic task, and let the hook use what is there.

`VmNicCleanTrafficIpExtensionPoint`, which adds addresses to those the clean traffic of a NIC lets through, has 5
seconds. Without an answer, or when it throws, the NIC keeps the addresses it has and the VM starts. The log names the
class, and a missing answer raises the alarm.

A `GlobalApiMessageInterceptor` has 30 seconds. Without an answer the API goes on with its message as it was before
the call; what the interceptor changes later is lost. Its `ApiMessageInterceptionException` refuses the API.

### Host connect check

A bean of the plugin that implements `org.zstack.header.plugin.sdk.HostConnectHook` (the plugin declares the bean as an
extension of that interface in its Spring file) is called at each connect of a KVM host, after the host's facts are
collected: `onConnecting(ctx, completion)` gets the host (`ctx.inventory()`, `ctx.isNewAdded()`), the plugin's facts
from the host (`ctx.pluginFacts(id)`, see "VM definition and host facts") and the status of its kvmagent part there
(`ctx.agentPluginStatus(id)`). Both are from the start of the connection: a part the management node pushes only during
it (see "Hosts that refuse or fail a plugin's kvmagent part") gives its facts at the host's next connection. The hooks
of all plugins run one after another, in the order of their class names. A hook that fails its completion or throws
fails the connect with `feature plugin[<id>] failed in HostConnectHook: <cause>` (for a throw the exception as its
`toString()` reads, as for every Java hook of the contract), and the hooks after it are not called: a new host is not
added, a host already added stays disconnected. Silence is no refusal: when a hook has not answered after 30 seconds,
the host connects without its answer (see "A call that does not end"), and a later answer is ignored and logged. A hook
is called on a thread of the platform, at most four calls of one hook at a time (the connects of several hosts); a
further call waits for its turn within its own bound, and one whose bound passes while it waits is not made. The connect
runs in the host's queue, so a hook delays every operation on the host while it runs: answer quickly.

### Data for the agent part

*Reserved, see [Contents](#contents): `RESTFacade`, `sdk.report` and `sdk.register_ha_cleanup_handler`.*

The management node part calls a path of its own agent part, below `/plugin/<id>/`, with a `KVMHostAsyncHttpCallMsg` to
the host and reads the answer from the reply. The example net-probe has both sides.

A bean of the plugin that implements `org.zstack.header.plugin.contract.AgentCommandPayload` (no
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
interrupted; its late answer is ignored and logged. The hook is still called for other commands; while four of its
calls hang, every further call fails at once with the cause `an earlier call has not finished`. So a hook that hangs
holds at most four threads of the platform, whatever the number of commands; a plugin whose hook hangs and is then
reloaded holds four threads per load of the platform's pool until the hung calls end. A hook runs on every call to a
path it lists, for every VM and host: keep it quick, and send no secret (the data travels in the command's body, which
the platform may log as it logs its commands). A plugin's hooks go with it when it is unloaded; a call that began
before still runs, and its data is still sent.

The agent part can call `sdk.report('disk-stats', '/plugin/disk-stats/io/change', {'count': 3})`
directly from its own loaded module. Supply the full path under your id, using letters, numbers, underscores and
hyphens in each segment. The SDK takes the command URL and `hostUuid` from the current host connection. It sends a
JSON object once, with no redirects or retries and a five-second socket timeout. The result is true for HTTP 2xx
only. An unconnected host, an old module, a missing handler and transport failures give false. An invalid path,
a different owner, a body other than a dict or a caller-supplied `hostUuid` raises ValueError. Send no secrets.
The UUID identifies the reporting host in the payload. It does not authenticate the sender. Check the host and
its resource associations before acting on an event. Use this for notifications that can be lost during upgrade.

`sdk.register_ha_cleanup_handler(plugin_id, fn)` registers `fn(vm_uuids)` with the host's existing asynchronous
network cleanup after HA fencing. Unloading removes the callback. A callback that already started may finish.

On agents with `sdk.register_firewall_refresh_event(plugin_id)`, register once in `start()`. The returned
`threading.Event` is set on host connect or reconnect and after an IPv4 or IPv6 filter-table restore through the agent's iptables
helpers. A plugin worker should reconcile once at startup, then wait, clear the event and read current state.
Several restores can share one wakeup. No plugin callback runs under the restoring thread's xtables lock.
External tools are outside this signal. Keep a periodic check and use `hasattr` for older agents. Unload and
failed startup remove the subscription. The plugin must stop its own worker.

The agent keeps the counters of packet-filter rules across its own changes only while a plugin on that host is
registered here. A part that reads rule counters registers in `start()`, even if it has no other use for the event.
Without such a plugin a change by the agent sets the counters of the IPv4 rules in the tables it writes back to zero,
as it does without plugins. Counters from before the registration may have been set back: take the first reading after
`start()` as the starting point.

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

`sdk.mask_reply_fields(plugin_id, *paths)`, called by a handler of the plugin's own path, marks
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

### A part in the console proxy

*Reserved, see [Contents](#contents).*

The console proxy is the agent on each management node that carries the consoles of the VMs to the browsers. A plugin
can have Python code in it, for example to count the open consoles of a VM:

```yaml
consoleproxy:
  plugins: agent/consoleproxy/
```

```python
from zstacklib.utils import jsonobject, plugin


class SampleSessions(plugin.Plugin):
    def start(self):
        self.config['register_sync_uri']('/plugin/sample/sessions', self.sessions)

    def stop(self):
        pass

    def sessions(self, req):
        cmd = jsonobject.loads(req['body'])
        return jsonobject.dumps({'success': True, 'count': count_sessions(cmd.vmUuid)})
```

The plugin supplies `count_sessions`. Its management node part asks the console proxy of its own node:

```java
Answer answer = restf.syncJsonPost("http://127.0.0.1:7758/plugin/sample/sessions",
        Collections.singletonMap("vmUuid", vmUuid), Answer.class);
```

- A package with this part must be signed, also where unsigned packages are allowed. The part has at most 10 MiB.
- The code runs as root in the process that carries all consoles of the node: keep it small. It imports the standard
  library, its own modules and the two modules above. It has no logger of its own.
- `start` registers at least one path, each below `/plugin/<id>/`. A handler gets the body as text in `req['body']`, the
  header in `req['header']`, and returns a text.
- `start`, `stop` and each call have 5 seconds, and a path takes one call at a time. A call that is late, fails or finds
  the path busy is answered `{"success": false, "error": "console plugin unavailable"}`. Why a call failed or a part did
  not start is in `/var/log/zstack/zstack-console-proxy.log` of the node.
- The node's firewall keeps the port to the node itself, and the console proxy asks for no login. Check in the API of
  the plugin who may ask.
- Each management node has a console proxy of its own, which knows the consoles it carries.
- The part follows an installation, an upgrade and an uninstall with the next ping of the console proxy, up to a minute
  later. A new version starts beside the old one and takes its place once it has started; otherwise the old one goes
  on. The page 插件和模块 says nothing about this part.

### Bytes between a browser and a host (contract 1.9)

`org.zstack.header.plugin.contract.ConsoleStream` lets a page talk to the plugin's part on a host in both directions,
key by key, through the console proxy that carries the consoles of the VMs. No further port is opened on the
management node.

```java
@Autowired
private ConsoleStream streams;

streams.open("sample-" + vmUuid, hostUuid, port, 60, completion);
```

- The page connects to `ws(s)://<hostname>:<port>/websockify?token=<token>` with the protocol `binary`, `wss` on an
  https page. The proxy opens a TCP connection to the port on the host's management address and passes the bytes on
  unchanged. It connects once more for every further window.
- Connect as soon as the answer is there. With nobody connected, the proxy ends itself after the console's setting
  `proxy.idleTimeout`, 60 s by default, also while the token is good. After a refused connection open the stream again.
- Use the same token for the same target every time, as here for one VM. Opening it again renews its time, and the
  proxy keeps a record of every token it was ever given, so a new one for each window would pile up.
- Do it in this order: the part on the host listens, then `open`, then the page gets the port and the token.
- The token says where to and is no secret. The part on the host listens only as long as it is needed, takes
  connections from the management nodes alone, and asks for a secret of its own before it gives anything away. Make
  the secret good for one connection and about a minute, and send it as the first bytes, never in the address, which
  logs keep.
- The part on the host sees the address the node has on its way there; with several networks that can be another one
  than `Platform.getManagementServerIp()`.
- The page learns of a refusal and of an end only as `close`, without a reason. Let the part on the host send its
  reason as text before it closes the connection.
- A host the platform does not know, a port outside 20000 to 30000 (what the hosts' firewall has open, setting
  `kvmagent.allow.ports`), more than 600 seconds and a token with other characters are refused.
- Check who may open it before the call: the platform does not know what the port offers.
- Nothing is stored. After the time the token is gone, also when the plugin is; a restart of the console proxy ends
  every connection. An open one goes on until the page or the part on the host closes it, so close them in `stop`.
- Each management node has its own console proxy. On an https page a browser refuses, without a question, a host name
  whose certificate it has not accepted: open the stream on the node whose address the page uses. A terminal for a VM
  belongs in the VM's console window (`console.action` in [Page slots](#page-slots)), which the platform opens at that
  address.

### Host candidates

A bean of the plugin that implements `org.zstack.header.plugin.contract.HostCandidateFilter` (no
extension declaration is needed, the plugin's beans are read when it loads) removes hosts from the candidates when the
platform picks a host for a VM: at a create, a start, a migration, and for the lists of candidate hosts (the
candidates for a new VM, for a migration). It runs after every filter of the platform (its adapter is declared with
the order -10000, below all of them): `refuse(vm, vmOperation, candidateHostUuids)` gets the VM as the allocation sees
it, the operation (`VmInstanceConstant.VmOperation` names: `NewCreate`, `Start`, `Migrate`, ...) and the uuids of the
candidates the platform left, all to be read only, and returns host uuid -> reason for the hosts this VM must not use
(empty or null for none). A reason is an `ErrorCode` with a code and the texts of the plugin, as `Platform.operr`
makes it from the plugin's `ORG_ZSTACK_PLUGIN_<ID>_` codes: users read it in their language. For a create the VM's
record exists, without a host; for the list of candidates for a VM not yet created, `vm` is a stand-in with the uuid
`Platform.FAKE_UUID` carrying the requested offering, image and default network. The filters of several plugins run
one after another in plugin id order, each seeing the candidates the earlier ones left (but see "When no host is left"
below).

动态资源调度 asks the same question before it advises or starts a migration, with the operation `Migrate` and the other
hosts of the cluster it looks at: in each of its runs once for each VM that could leave a host above the threshold. A
filter that throws or refuses every host keeps the VM where it is. After a call that reached the bound of 5 seconds the
rest of the run asks no filter; the migration itself still does.

What a filter costs: it must answer in milliseconds from what the plugin already holds, with no call to a host and no
long query. By default (the global config `hostAllocator.concurrent` of category `hostAllocator` is false) a
management node allocates hosts one allocation after another in a single queue, and the allocation waits for the
filter on that queue's thread: a filter's time is added to every VM create, start and migration waiting behind it on
that node, and to the lists of candidate hosts. The bound is 5 seconds per call, counted from the allocation's call;
with the global config `hostAllocator.usePagination` on, the allocation calls the filter once per page of hosts and
the bound applies to each page. A filter that throws fails the allocation with `feature plugin[<id>] failed in
HostCandidateFilter: <cause>`. One that does not return within its bound refuses no host, unless it must answer (below): the
allocation goes on with the hosts it was asked about (see "A call that does not end"). The call is not interrupted, its late answer is ignored
and logged. With `hostAllocator.concurrent` on, at most four calls of one filter run at a time and a further call waits
for its turn within its own bound; one whose bound passes while it waits is not made and refuses no host either.

**When no host is left (contract 1.11).** A filter may look at all candidates, such as one that keeps a VM off a host only
while there is another. Then it matters when it is asked. Say plugin A refuses host 1 while another host is left, and B
refuses every host but host 1: asked in this order they leave no host, the other way round they leave host 1. The names
of the packages must not decide that, so where no host is left the platform asks again. Each package that refused hosts
before the last one is asked once more after all others: these come in their order, beginning with all candidates, and
this package gets the hosts they leave. The first round that leaves a host decides. In such a round no host is used
without the answer of each filter, whether it must answer (below) or not. Nothing is asked twice while hosts are left,
nor when one package alone refuses hosts. So `refuse` can be called more than once for one allocation, with other
candidates each time: do not count the calls in it. A platform of an earlier contract asks each filter once, in the order
of the names.

If no round leaves a host, the allocation fails with the error of the first one: `feature plugin[<id>] failed in
HostCandidateFilter: left no host: <host uuid>: <reason>; ...`, at most five hosts listed and the rest counted (`and
<n> more`), the reasons of plugins that refused other hosts before it after them. That text, in English, is the
error's `details`; its message is the first host's reason in the user's language, and the listed reasons are the
error's `causes`. A filter that cannot decide throws an `OperationFailureException`: its error fails the allocation as
it is. The allocation treats these failures as it treats a platform filter that leaves no host: a VM operation fails
with that error, a list of candidate hosts comes back empty, and with pagination on, the allocation goes on with the
next page of hosts. A plugin's filters go with it when it is unloaded; a call that began before still runs, and its
answer is still used.

**A filter that must answer (contract 1.10).** By default no answer means no objection. A filter whose rule must hold in
any case overrides `mustAnswer()` and returns `true`. Then a create, a start, a clone or a migration that somebody asks
for fails when the filter does not answer within its bound or breaks with an exception. The user reads: 插件“…”在 5 秒内
没有答复，无法确认物理机是否符合要求，操作没有进行, and that an administrator can disable the plugin on the page. The plugin
list shows the plugin as not responding, and the alarm comes, as for every hook. 动态资源调度 leaves a VM where it is.
While such a filter hangs, no VM can be created, started by hand or migrated, a host whose VMs must move away cannot be
put into maintenance mode, and the lists of candidate hosts come back empty: declare it only for a rule that is worth
that, and answer from memory. `mustAnswer()` does not hold for a start by 高可用, because a plugin that hangs must not
keep VMs down after a host has failed; that start goes on without the answer, and what the filter does answer counts
there too. Once the plugin is disabled, nothing asks it any more. On 1.8 and 1.9 no answer refuses nothing.
Before you deliver such a package, create a VM once while its filter hangs and once while it throws: both are refused
with the text above, and after 停用 the VM is created.

For example, a filter that keeps some hosts free holds their uuids in memory:

```java
public class ReservedHosts implements HostCandidateFilter {
    private volatile Set<String> reserved = Collections.emptySet();

    public Map<String, ErrorCode> refuse(VmInstanceInventory vm, String vmOperation, List<String> candidateHostUuids) {
        Map<String, ErrorCode> refused = new HashMap<>();
        for (String hostUuid : candidateHostUuids) {
            if (reserved.contains(hostUuid)) {
                refused.put(hostUuid, Platform.operr("ORG_ZSTACK_PLUGIN_SAMPLE_10001", "the host is reserved"));
            }
        }
        return refused;
    }
}
```

### Soft host preference

A plugin Spring bean implementing `org.zstack.header.plugin.contract.HostCandidatePreference` can prefer some
of the hosts left at the platform's soft avoidance step. The callback receives the VM UUID and cluster UUID (which can
be absent), operation, allocation purpose, requested memory in bytes, the requested vCPU count (zero if unknown) and a
read-only, ordered host UUID to cluster UUID map. The check is skipped for lists, HA prechecks, missing VM context and
groups with fewer than two hosts. For example, this bean suggests the VM's own cluster, but only during HA recovery:

```java
public class HomeCluster implements HostCandidatePreference {
    public Set<String> prefer(String vmUuid, String vmClusterUuid, String vmOperation, String purpose, long memoryBytes,
                              int cpuNum, Map<String, String> hostClusters) {
        if (vmClusterUuid == null || !"HA_START".equals(purpose)) { // the other purpose is ALLOCATE
            return Collections.emptySet();
        }
        return hostClusters.keySet().stream().filter(host -> vmClusterUuid.equals(hostClusters.get(host)))
                .collect(Collectors.toSet());
    }
}
```

All hosts remain available for fallback. Storage and scheduling tiers, explicit avoidance and hard filters are
preserved. A preference puts a subset first in stable order. Each later bean can break ties within
the best remaining subset. The next platform sort still sees the full non-avoided group and can apply its own rules,
such as GPU or VM load. Overriding `preferAsTier()` to return `true` puts a strict subset into its own first group.
Subsequent sorts then rank only that group. If reservation fails for the entire group the other candidates are still
tried. The method defaults to `false`. Allocators without this step do not call the hook. No preference is applied for
a null or empty set, a set including an unknown host, a failure or a timeout. Answer from local data. The same
five-second limit and late-call handling as for host filters apply. A filter may reject a host. A preference cannot.

**The order (contract 1.10).** The platform sets it, not the name of a package. A bean says what kind its preference is
with `kind()`: `HostCandidatePreference.LOCATION` for a place, such as the cluster the VM comes from, or
`HostCandidatePreference.LOAD` for the hosts with the most room. Those for a place are asked first, then the ones without
a kind, those for the load last: a VM first stays where it belongs, and the load decides among what is left. Beans of
the same kind go in plugin ID order, as all of them do on 1.9. Filters need no such order: where they leave no host, the
platform asks them again in other orders, see "When no host is left" in [Host candidates](#host-candidates).

```java
    @Override
    public String kind() {
        return HostCandidatePreference.LOCATION;
    }
```

### Operation checks

Implement `OperationCheck.refuse(Map<String, String> facts)` and register the bean under the operation
name in the plugin's Spring XML. For example:

```xml
<bean id="snapshot.revert" class="org.example.ProtectVolume"/>
```

```java
public ErrorCode refuse(Map<String, String> facts) {
    return protection.isProtected(facts.get("volumeUuid"))
            ? Platform.operr("ORG_ZSTACK_PLUGIN_VOLUME_GUARD_10001", "the volume is protected") : null;
}
```

The plugin owns the protection data and the reason. The operation fails with the plugin's own error, so a user reads
the text the plugin ships for its code, in their language; the log names the plugin. A null answer continues the
native path with all its checks. Several plugins can refuse the same operation. Each has at most one bean for that
name. An unknown operation fails registration. Checks run in plugin ID order until the first refusal. A thrown
`OperationFailureException` refuses the operation with its error. Any other exception refuses it with `feature
plugin[<id>] failed in OperationCheck: <cause>`. A check without an answer after 30 seconds, the wait for one of the
four places of its bean included, refuses nothing and the operation goes on (see "A call that does not end"). A
timeout does not interrupt a running check. An unloaded check cannot refuse through a late reply. Use local reads,
avoid side effects and do not assume a session or a single call per request.

| Bean name | Read-only string fields | Platform call site |
| --- | --- | --- |
| `vm.create`, `vm.start`, `vm.stop`, `vm.reboot`, `vm.destroy` | `vmUuid`, `vmState`, `hostUuid` | VM pre-checks including start of a newly created VM, and before forced destruction dispatch |
| `vm.migrate` | VM fields plus `vmName`, `destHostUuid` | A live migration, once its destination is chosen and before anything moves |
| `vm.attachVolume`, `vm.detachVolume` | VM fields plus `volumeUuid`, `shareable` | After native pre-checks succeed |
| `volume.create` | `volumeUuid`, `volumeType`, `size` in bytes, `shareable`, `vmUuid`, `primaryStorageUuid` | Before the regular and data-volume creation extension callbacks and persistence |
| `volume.delete` | `volumeUuid` | Cascade preflight and direct volume deletion, before native deletion callbacks |
| `snapshot.create` | `volumeUuid`, `primaryStorageUuid`, `size` in bytes | Before the snapshot manager creates the tree |
| `snapshot.revert` | `snapshotUuid`, `volumeUuid` | Group preflight and the individual volume's revert flow, before any protective snapshot |
| `snapshot.delete` (1.9) | `snapshotUuid`, `volumeUuid`, `snapshotGroupUuid`, `snapshotUuids`: it and those that go with it, separated by commas | Before a snapshot is deleted, by a user, a job or the platform itself; not when its volume goes as a whole |
| `vm.expunge` (1.9) | VM fields | Before a destroyed VM goes for good, with its root volume |
| `volume.expunge` (1.9) | `volumeUuid` | Before a deleted data volume goes for good |
| `job.start` (1.9) | `jobUuid`, `jobType`, `jobGroupUuid`, `targetResourceUuid`, `triggerUuid` | Each run of a scheduled job, before it does anything |

Optional values can be null. These checks run for internal messages and scheduled tasks reaching the same
handlers. They do not make a multi-resource operation atomic. A group or cascade can check several resources
up front and check them again at execution, possibly on another management node. Keep policy consistent
across nodes. Storage-driver-specific operations and direct database cleanup are separate paths.

The names marked 1.9 are reserved (see [Contents](#contents)) and require `requires.contract: ">=1.9"`:

- `job.start` has 5 seconds. A refused run ends as a failed one: one line in the job's history with the plugin's error,
  one failed job in the result of its group and in the platform's alarm about it. To let the job run later, send
  `RunSchedulerTriggerMsg` (`triggerUuid`, `jobUuids`, a new `fireInstanceId`) to `SchedulerConstant.SERVICE_ID` by the
  uuid of the job; the check is asked about that run too.
- `snapshot.delete` is asked about each snapshot of a group; those it does not refuse are deleted. Of a batch it is asked
  once for each chain: about the oldest snapshot, with all that go with it in `snapshotUuids`, and a refusal keeps them all.
  So look at `snapshotUuids`.
- `vm.expunge` and `volume.expunge` are asked when a user expunges the resource and at each clean-up of the platform
  after `expungePeriod`. With the deletion policy `Direct` a deletion is final at once: `vm.destroy` and `volume.delete`
  are asked about it. VMs and volumes that the platform makes for fault tolerance, V2V or a backup are expunged as well,
  and a refusal can make that work fail: refuse only what the package knows.

Silence lets a deletion go on, so a check can hold a deletion back but is no proof that a resource stays.

`vm.migrate` is asked for both kinds of live migration, the platform's migrate call and a migration together with its
storage. A refusal stops either as a migration the platform refuses at that point: nothing has moved (no volume is
created on the destination storage), the destination's reserved CPU and memory are returned, the platform's migrate
extensions are told the migration failed (`failedToMigrateVm`), and the VM keeps running on its source host.

### Ill VMs

*Reserved, see [Contents](#contents): `VmHealthReview`.*

A bean of the plugin that implements `org.zstack.header.plugin.contract.VmHealthCheck` (no extension declaration is
needed; at most one per plugin) says which running VMs of a host are ill there, and why. The platform's high
availability decides what follows. For example:

```java
public Map<String, String> unhealthy(VmHealthContext context) {
    return context.vmUuids().stream().filter(stalled::contains).collect(Collectors.toMap(vm -> vm, vm -> "DISK_STALL"));
}
```

`vmUuids()` are the running user VMs on `hostUuid()` with high availability (`NeverStop` or `OnHostFailure`) that do
not inhibit it at the moment; a host without one is not asked about. `nicLinks()` has those of them with SR-IOV NICs:
VM uuid -> NIC uuid -> interface of the host -> whether it has a link, as the host has just reported it. It is empty
when no VM has such a NIC, and a NIC whose interfaces are not known is not in it. The answer is VM uuid -> kind of the
fault (`[A-Z][A-Z0-9_]*`, at most 64 characters), which the VM's history shows. A VM without an entry has no finding; an
entry for another VM and a kind of another form are ignored.

The management node that has the host asks its own copy of the plugin whenever it has read the state of the host's
interfaces: every `host.networkStateSync.interval` seconds (category `mevoco`, 600 by default) and, with the host's
next ping, after an event of one of its links and after a reconnect. Answer within 500 ms from what the plugin already
knows. A call that throws or is late counts as no finding, and the findings of the other plugins stand. As long as a
late call still runs, the plugin is not asked again. Calls for several hosts can overlap.

A plugin that learns of a fault in between need not wait for that: `VmHealthReview` of the same package, which it gets
by `@Autowired`, has the host read, and the plugins asked, at once:

```java
review.checkHost(vm.getHostUuid());
```

It can be called on any management node. The copy of the plugin on the node that has the host is the one asked, so a
fault that another node found must be where that copy sees it, in a table of the plugin, before the call. A host is read
like this at most once in 30 seconds: the calls in that time and those made while the host is being read count as one,
which the host's next ping after it serves (`ping.interval` of category `host`, 60 seconds by default). A host that is
not connected is left alone, without an error; its reconnect brings a check anyway.

A plugin is asked only while the administrator has its id in the global config `vm.health.providers` of category `ha`
(ids separated by commas, empty by default), high availability is on (`enable` of the same category) and the license is
an enterprise one. The management nodes that take part must have the same package of the plugin loaded.

What follows a finding is a live migration inside the cluster; a VM that cannot be live-migrated gets nothing; a
hanging guest is not cured by it (a plugin can restart it through the platform's own operations). Before it moves a VM
the platform reads the host and asks the plugin again: within 5 seconds the VM must have the same kind of fault once
more, and the same links. An event of one of the host's links in between withdraws the finding. The destination is a
host that the platform's allocation offers, so a `HostCandidateFilter` ("Host candidates") keeps the VM off hosts with
the same fault; the interfaces that the VM's SR-IOV NICs need there must have a link too. Over all plugins, at most
three such migrations start in a cluster per minute, one per VM, and none while more than half of its connected hosts
have findings.

### Per-resource settings

A plugin defines a setting in Java and in `classes/globalConfig/<id>.xml`, where it has its default:

```java
@GlobalConfigDefinition
public class SampleConfig {
    public static final String CATEGORY = "sample";

    @GlobalConfigValidation(inNumberRange = {1, 365})
    @BindResourceConfig({VmInstanceVO.class}) // a VM can have a value of its own
    public static GlobalConfig KEEP_DAYS = new GlobalConfig(CATEGORY, "keepDays");
}
```

```xml
<globalConfig xmlns="http://zstack.org/schema/zstack">
    <config>
        <category>sample</category>
        <name>keepDays</name>
        <description>How many days a snapshot is kept</description>
        <defaultValue>30</defaultValue>
        <type>java.lang.Integer</type>
    </config>
</globalConfig>
```

`SampleConfig.KEEP_DAYS.value(Integer.class)` reads the value of the cloud,
`rcf.getResourceConfigValue(SampleConfig.KEEP_DAYS, vmUuid, Integer.class)` the one of a VM (`rcf` is the autowired
`ResourceConfigFacade`). The row on the settings page is a line in `ui/slots.json` ("Settings on the global settings
page").

A static `GlobalConfig` field of a plugin class annotated `@BindResourceConfig({VmInstanceVO.class, ...})`, its
config declared in the plugin's `classes/globalConfig/*.xml` in the category of its id, is bound when the plugin
loads: the resource config APIs list and set it per resource and `ResourceConfigFacade.getResourceConfigValue(gc,
uuid, cls)` reads it, as for a platform config. A plugin's `@BindResourceConfig` applies to the configs it declares
itself: a field on any other config (a platform config too), a field whose config is bound already, or one that is
not a static global config fails the load, naming the plugin. When the plugin is unloaded the
binding goes, with its event callbacks: the APIs then refuse its identity as any unknown one. The values set per
resource stay in `ResourceConfigVO` while the plugin is installed and are used when it loads again; an uninstall
removes them (below). Only the admin sets the per-resource value of a config a plugin declares, and only through the
resource config APIs: they refuse an update, a batch update or a delete of such
a setting unless the session is the admin account's (`ORG_ZSTACK_RESOURCECONFIG_10010`, "the resource
config[category:..., name:...] belongs to a feature plugin, only the admin can set or delete its value"), and a batch
holding one such setting is refused as a whole. Such a setting has no system tag form: the tag
`resourceConfig::<category>::<name>::<value>` naming it is refused with the same error, for the admin too, where an
API's system tags are checked (the top-level `systemTags` of a create API; the tag APIs refuse every resource config
tag, as before), and is ignored, with a warning in the management node log, wherever else it reaches the platform (a
tag field that is not checked, an inner message): the operation goes on and the value is not set. Reading the values
keeps the platform's rule (an account reads them on the resources it may access); writing the platform's own settings,
by the APIs or by the tag, is as before: the resource's owner may set them.

A plugin may check a new value and follow a change of its own settings with the callbacks the
platform's modules use. `GlobalConfig.installValidateExtension` refuses a global value by throwing
`new OperationFailureException(argerr("ORG_ZSTACK_PLUGIN_<ID>_<n>", fmt, args))`: the API answers this error, and each
user reads it in their own language from the plugin's `global-error-<locale>.<plugin id>.json` (see "Query APIs of a
plugin"). A `GlobalConfigException` refuses too, but its text reaches every user as it is written.
`ResourceConfigFacade.getResourceConfig(gc.getIdentity())` gives the per-resource setting: `installValidatorExtension`
checks a value of a resource, `installLocalUpdateExtension` and `installLocalDeleteExtension` run on the management node
that took the API, `installUpdateExtension` and `installDeleteExtension` on every node. Install them in
`Component.start()`, only on settings the plugin declares itself: they go with the setting when the plugin is unloaded.

### Another default for settings of the platform

A package can give global settings of the platform another default for as long as it is loaded. It declares a group of
them as a bean under `classes/pluginSpringConfigXml/`, which needs no plugin jar:

```xml
<bean id="agentMemory" class="org.zstack.header.plugin.contract.DeclaredDefault">
    <constructor-arg>
        <map>
            <entry key="kvm.kvmagent.physicalmemory.usage.alarm.threshold" value="2147483648"/>
            <entry key="kvm.kvmagent.physicalmemory.usage.hardlimit" value="5368709120"/>
        </map>
    </constructor-arg>
</bean>
```

A key is the setting's category, a dot and its name. The values are in effect while every setting of the group still has
the platform's default: an administrator who changes one of them selects the platform's values for the whole group, and
resetting it brings the plugin's back. So give each setting that somebody may want to change alone a bean of its own.
What is stored in the database is never touched, and unloading the plugin ends
the effect. Each value passes the check of its setting when the package loads. One setting takes a default from one
plugin only; a second plugin that names it fails to load. Settings that the platform checks against each other, such as
`mevoco.aio.native` and `kvm.vm.cacheMode`, belong into one group, also one that keeps the platform's value: an
administrator's change of either then ends the group and is not refused because of the plugin's value of the other.

The listeners that the platform's modules install for a setting run on every management node when its value in effect
changes: after the plugin has started, when it is unloaded, and for the whole group when an administrator changes or
resets one of its settings. In an upgrade of the package they run for the values that differ; the platform's value is
not in effect in between.

**When the package is removed, or cannot be loaded when a node starts, the platform's value is back and its listeners
run at once.** Some delete then what the platform keeps no longer: with `prometheus.storage.local.retention` at 12, the
monitoring data older than the platform's 6 months. A package that keeps something longer than the platform says so in
its `description`. The window that asks for the confirmation of an uninstallation has one line for each setting with
the package's value: its name, this value and the platform's.

When a node starts, the values are in effect before the platform's components start, so a setting that is read only at
the start has the plugin's value too; after the installation on running nodes it needs a restart, which the author finds
out by trying. This holds for a map as above: write the values as literals. A value with a placeholder (`${...}`) or a
map given by a reference is in effect when the package has loaded, which is after the platform's components started.

These settings take no other default, the load fails naming the setting and the reason:

- a plugin's own (also its `list.defaultOrder.<list>`), and one the platform does not have;
- the category `quota`: each account copies the stored value; the category `encrypt`: it says how stored data is
  encrypted;
- one that holds a secret: its name ends with `password`, `secret` or `token`;
- those whose change is carried out by one management node only: `billing.billing.enable`,
  `console.agent.ping.interval`, `cryptoAuthentication.crypto.authLogin.enable`, `ha.enable`, `ha.network.group.enable`,
  `ha.self.fencer.strategy`, `ha.vm.ha.strategy`, `keyProvider.default.keyProviderUuid`, `kvm.host.ksm`,
  `kvm.memory.ksm.*`, `kvm.memory.writeback.*`, `kvm.memory.zram.*`, `mevoco.enableSpiceChannelSupportTLS`,
  `mevoco.overProvisioning.memory`, `mevoco.overProvisioning.primaryStorage`, `networkPlugin.gratuitousARP.interval`,
  `scim.receiver.enabled`, `twofa.twofa.enable`.

A query of the global settings, `zstack-ctl` and anything else that reads the database show the stored value, the
platform's default. The list of plugins has the values in `declaredDefaults` (`category`, `name`, `value`, `inEffect`).
`inEffect` is `false` while an administrator's value counts, and for a setting that needs the enterprise licence on a
platform without it: such a setting keeps the platform's default. While the plugin's value is in effect, an
`UpdateGlobalConfig` call with the platform's default is refused (`ORG_ZSTACK_CORE_CONFIG_10006`): that value is stored
already and the plugin's would stay. A caller that sends unchanged values back gets this error as well: send only what
changes.

### Other words for an error of the platform (contract 1.9)

*Reserved, see [Contents](#contents).*

A package has the messages of its own errors in `classes/i18n/globalErrorCodeMapping/global-error-<locale>.<plugin id>.json`
(see "Query APIs of a plugin"). A code of the platform in this file gives that error other words while the package is
loaded, `global-error-zh_CN.sample.json` for example:

```json
{"ORG_ZSTACK_STORAGE_SNAPSHOT_10022": "快照 %s 现在是 %s 状态，请等它恢复为 Ready 后再还原"}
```

- An answer carries the code in `globalErrorCode`. The platform's messages stand in
  `WEB-INF/classes/i18n/globalErrorCodeMapping/global-error-<locale>.json`; a language without a text keeps the platform's.
- The text shows all arguments that the platform's one in this language has: each as `%s` in the same order, or as
  `%2$s` with its number. The packer refuses it otherwise. A platform whose own text has other arguments by then keeps its
  words, and the management node's log names the code.
- The words change in the answers of the APIs, for the pages too, and in the message of a task that fails from then on.
  The code, the logs and what is stored already stay. A few errors have an explanation (`messages` in the answer), which
  the pages show in place of the text: it stays the platform's.
- Of two packages with a text for the same error, the first in the order of the ids counts.

### More guest systems (contract 1.9)

*Reserved, see [Contents](#contents).*

A package can add guest systems to the list a user takes one from for an image or a VM. `classes/guestOs/guestOsCategory.xml`
names them, in the form of the platform's own file:

```xml
<category xmlns="http://zstack.org/schema/zstack">
    <osInfo>
        <platform>Linux</platform>
        <name>Sample OS</name>
        <version>1</version>
        <osRelease>Sample OS 1</osRelease>
    </osInfo>
</category>
```

A system that does not run on the hardware a VM has by default gets a line in `classes/guestOs/guestOsCharacter.xml`, one for
each architecture, with any of `acpi`, `x2apic`, `cpuModel` and `nicDriver`:

```xml
<character xmlns="http://zstack.org/schema/zstack">
    <osInfo>
        <architecture>x86_64</architecture>
        <platform>Linux</platform>
        <osRelease>Sample OS 1</osRelease>
        <nicDriver>e1000</nicDriver>
    </osInfo>
</character>
```

- `osRelease` is what the user sees and what an image and a VM keep. It has at most 64 characters, `name` and `version` at
  most 32, and `platform` is `Linux`, `Windows` or `Other`, the same in both files. Only `version` can be empty. The
  package does not load otherwise.
- A system of the platform stays as it is, also when a package names it. Of two packages with the same system the first in
  the order of the ids counts.
- With the package, or when it is disabled, its systems leave the list. Images and VMs keep the name, and a VM keeps its
  CPU model and NIC drivers; for `acpi` and `x2apic` it has the platform's default from its next start.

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
matches, and an admin-only tag from an account that is not an admin); after the unload it refuses them again. This
holds for the calls of every page that creates a resource and offers a `form.field` ("Page slots"). Many other create
calls take no tags: their message has no `@TagResourceType`, and with a tag they are refused (`ORG_ZSTACK_TAG_10007`).
The platform checks no system tags of calls that do not create a resource: on such a call (a resize, an update) the
plugin checks its own option, its value and who may give it, in a `GlobalApiMessageInterceptor` of its own. Tags
given stay in `SystemTagVO` with their resources after an uninstall, unless the plugin's `lifecycle.cleanup` deletes
them.

A new VM gets a copy of the tags on its image and its instance offering, those of a plugin too. The copy has the UUID of
the VM and the `resourceType` `VmInstanceVO`, also when the tag is declared for `ImageVO` or `InstanceOfferingVO`. Where
only the image or the offering counts, compare `resourceType` as well. Tags made with `creator.inherent = true` are not
copied.

A plugin's own code writes such a tag through its field, with `org.zstack.tag.SystemTagCreator`:

```java
SystemTagCreator creator = REMINDER.newSystemTagCreator(vmUuid);
creator.setTagByTokens(Collections.singletonMap("time", time));
creator.recreate = true; // the new value takes the place of the earlier one
creator.create();
```

A tag carrying a secret is marked `@SensitiveTag(tokens = {"<token>"})` (`org.zstack.tag.SensitiveTag`)
on its `PatternedSystemTag` field. While the plugin is loaded, the values of those tokens are printed `*****`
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

### Plugin resource types

A resource with a platform UUID, name and owner can be a plugin `@Entity` extending `ResourceVO` directly.
List just the plugin subclass in `mn.entities`. Give it a unique simple class name and use the platform's
joined inheritance schema. The plugin's table shares its UUID with the base row, by exactly one foreign key: an
uninstall with data deletion follows it to the base rows and refuses a table without one. Keep the base table
and platform tag and owner tables out of the plugin schema and entity list.

```sql
CREATE TABLE IF NOT EXISTS `zstack`.`ProbeThingVO` (
    `uuid` varchar(32) NOT NULL,
    `name` varchar(255) NOT NULL,
    `size` bigint unsigned NOT NULL,
    PRIMARY KEY (`uuid`),
    CONSTRAINT `fkProbeThingVOResourceVO` FOREIGN KEY (`uuid`) REFERENCES `zstack`.`ResourceVO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
```

```java
@Entity
@Table
@PrimaryKeyJoinColumn(name = "uuid", referencedColumnName = "uuid")
public class ProbeThingVO extends ResourceVO implements OwnedByAccount {
    @Column
    private String name;
    @Column
    private long size;
    @Transient
    private String accountUuid;
```

Implement `OwnedByAccount` for an owned resource. Supply the validated account before persisting
the entity in the transaction. The standard resource callback writes the simple resource type,
fully qualified concrete type and display name. The account lookup uses the plugin's registered
persistence unit. During unload the platform drops the resource type and tag registration after
draining the plugin. Unloading keeps stored rows for reinstall. A rollback that keeps data and a
permanent uninstall with data deletion need separate verification. Neither sharing nor arbitrary cross-unit
joins are supported. Only a resource can implement `OwnedByAccount`: the load refuses any other entity that does.

**Open to projects.** A package with resources can open APIs to the members of a project ("Project access") when each
of its resources implements `OwnedByAccount`. If one does not, all its APIs stay in `adminOnlyAPIs`. The packer and the
load refuse it otherwise, and say both ways out.

```java
permissionBuilder().name("contract-probe.things")
        .normalAPIs(APICreateProbeThingMsg.class, APIDeleteProbeThingMsg.class, APIQueryProbeThingMsg.class).build();
```

The platform then goes by the owner of a row, and the plugin has nothing to filter:

- A query lists and counts the rows of the caller's own account, for a member of a project those of the project. An
  administrator gets all.
- An API whose UUID has `@APIParam(resourceType = ProbeThingVO.class, checkAccount = true)` is refused for the row of
  another owner, in the words the platform has for its own resources. An administrator is not checked. A UUID that does
  not exist is refused as not found; with `successIfResourceNotExisting`, as deletes have it, the answer is success.
- A limit by number counts the rows ("Limits per account").
- `ChangeResourceOwner` moves a row to another account, with all of this.
- When an account or a project is deleted, its rows go to the administrator, as the platform's own resources do. A row
  of a package that is not loaded at that moment has no owner afterwards: administrators alone find it.

### Limits per account

*Reserved, see [Contents](#contents).*

For a package named `quota-probe`, declare the following bean in its Spring XML. The bean id is
the platform quota name. Replace hyphens in the package id with underscores and append a dot and
a unique counter name. Keep this name stable on upgrade.

```xml
<bean id="quota_probe.num" class="org.zstack.header.plugin.contract.ResourceQuota">
    <constructor-arg value="org.zstack.plugin.t11.ProbeResourceVO"/>
    <constructor-arg value="2"/>
    <constructor-arg>
        <list value-type="java.lang.Class">
            <value>org.zstack.plugin.t11.APICreateProbeMsg</value>
        </list>
    </constructor-arg>
</bean>
```

Declare an owned resource from this package's `mn.entities`, a nonnegative default and this
package's creation APIs. Each request must create exactly one resource. List every such API.
The platform counts account references matching both the resource type and the concrete class
and checks the receiving account for a matching change of ownership. An existing account with
no stored limit uses the declared default. Setting its quota through the platform saves an override.
Unloading withdraws the checks and usage entry. The stored override survives a reload.

Quota declarations grant no API permissions.

No quota limits an administrator. To limit what the members of a project create, open the creation APIs to them
("Plugin resource types", "Open to projects").

**By amount.** A limit on gigabytes, or on a request that takes several units at once, needs two numbers
from the plugin: what an account uses now, and what a call asks for on top. A call passes when both together stay
within the limit.

```java
public static ResourceQuota size() {
    Map<Class<? extends APIMessage>, ToLongFunction<APIMessage>> requested = new HashMap<>();
    requested.put(APICreateBackupMsg.class, msg -> ((APICreateBackupMsg) msg).getSizeInGb());
    requested.put(APIImportBackupsMsg.class, msg -> ((APIImportBackupsMsg) msg).getTotalInGb());
    return new ResourceQuota(500, Backups::usedGb, requested);
}
```

```xml
<bean id="quota_probe.size" class="org.zstack.plugin.t11.Backups" factory-method="size"/>
```

The name, the default and the administrator's own value work as for a counter. The rest differs:

- All numbers of a quota have one unit, the default's too. A number below zero counts as zero.
- The calls can be the package's own APIs and the platform's (`APICreateDataVolumeMsg`), each a class that is not
  abstract.
- Both functions run for every checked call, on a thread of the platform and for at most 10 seconds each. Let them read
  the database only. One that throws or takes longer refuses the call with an error that names the plugin, and the list
  of an account's quotas leaves the quota out.
- A change of ownership is not checked: the platform does not know what the resource amounts to.
- What an account owns stands in `AccountResourceRefVO`, how much each row amounts to in the plugin's own table. One
  query cannot join the two, so read the UUIDs first and add up in a second one:

```java
private static long sizeOf(String account) {
    List<String> uuids = Q.New(AccountResourceRefVO.class).select(AccountResourceRefVO_.resourceUuid)
            .eq(AccountResourceRefVO_.accountUuid, account)
            .eq(AccountResourceRefVO_.concreteResourceType, ProbeThingVO.class.getName()).listValues();
    return uuids.isEmpty() ? 0 : SQL.New("select sum(t.size) from ProbeThingVO t where t.uuid in (:uuids)", Long.class)
            .param("uuids", uuids).<Long>find();
}
```

Two calls at the same moment can both pass a quota of either kind. A limit that must hold exactly is checked once more
where the plugin stores the row. The quota pages of the Cloud UI show the platform's quotas only; an administrator reads
a plugin's with `GetAccountQuotaUsage` and sets it with `UpdateQuota`.

### Query APIs of a plugin

A plugin's query API is a platform query over its own entity: an `@Entity` of the plugin (in `mn.entities`), an
inventory class annotated `@Inventory(mappingVOClass = <the entity>.class)`, and an `APIQuery<X>Msg` extending
`APIQueryMessage`, annotated `@AutoQuery(replyClass = ..., inventoryClass = ...)` and `@RestRequest(path = "/<plugin
id>/<things>", method = HttpMethod.GET, responseClass = ...)`, admin-only unless opened to projects, its reply extending
`APIQueryReply` with `setInventories(List)`. When the plugin loads, the platform adds the query metadata of its
`@Inventory` classes (those of its own class loader), as it does at start for its own; while it is loaded, `GET
/<plugin id>/<things>?q=<field>=<value>&limit=&start=&sort=+<field>&count=` answers as a platform query does, on
every node, `@APINoSee` fields left out. A plugin's query stays within the plugin's own inventories,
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

For every API of a plugin: a field named in `@RestResponse` needs a public getter, a name in the path of `@RestRequest`
a public setter, and a class of the plugin inside a message between management nodes a getter for each field. Neither
the compiler nor the packer sees that one is missing. The call then fails when it runs, over REST or, on a pair, with
`unable to parse message from HTTP` on the other node. So call each API of a plugin once over REST on a pair.

A reason a plugin stores (why a job of it failed, say) is kept as an error, so that each caller reads it in its own
language: the plugin makes it with a code of its own and format arguments (`Platform.operr(code,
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

The platform reads the files under `classes/` itself. The plugin's Java code sees the jars of its `lib/` and not this
folder: a file the code reads has to be in the jar as well.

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

A failed task keeps a plugin's error for its reader too. It can be a task of the platform,
a live migration that a check or a host filter of the plugin refuses, or one of the plugin's own. The task's `message` has
the plugin's text in Chinese and in English, also when the platform names the error only as the cause of its own. Its
`detail` stays the English text, and a page in another language shows that.

#### Validating a plugin's query filters

A `GlobalApiMessageInterceptor` can
read the `QueryCondition` objects returned by `APIQueryMessage.getConditions()`.
Register only the package's query message class. Check the field name and operator before
validating a value. For example, a literal IP validator for equality must leave pattern
matching and unrelated fields alone. Reject invalid filters using the normal API argument
error. Keep the same validation in the page to give immediate feedback to users.

### Requests that can go together

*Reserved, see [Contents](#contents).*

`org.zstack.core.thread.CoalesceQueue` hands requests of one kind over in batches: while a batch of a signature runs,
further requests with that signature wait, and all of them make up the next batch. Use it for what a host or a router
takes one at a time, so that ten quick changes become two commands and not ten:

```java
private final CoalesceQueue<String> sets = new CoalesceQueue<String>() {
    @Override
    protected String getName() {
        return "volume-guard-sets";
    }

    @Override
    protected void executeBatch(List<String> listenerUuids, Completion completion) {
        send(listenerUuids, completion);
    }
};

sets.submit(routerUuid, listenerUuid, completion);
```

The completion of every request in a batch gets the batch's outcome. `ReturnValueCoalesceQueue` gives each request an
answer of its own, which `calculateResult(item, batchResult)` takes from the batch's. The platform tells queues apart by
name, so begin it with the plugin's id. A batch that never completes its completion holds all later ones of its
signature. The queue is one of the management node's: the other node has its own.

### Plugin long jobs

For an export in plugin `job-probe`, declare the plugin's own API message in the descriptor.

~~~yaml
mn:
  longJobs: [org.zstack.plugin.jobprobe.APIPlugin_job_probe_ExportMsg]
~~~

The platform stores the simple class name in `LongJobVO`. Use `APIPlugin_`, the plugin id with each
hyphen replaced by an underscore, another underscore, the action (an uppercase ASCII letter followed
by ASCII letters or digits), and `Msg`. Keep the result within 255 characters. Use a top-level class.
The package check compares this list with the actual `@LongJobFor` annotations. Keep the same names
and support reading existing job data on upgrade.

1. Register the API and its normal permissions. After validation, submit `SubmitLongJobMsg` to the
   local longjob service with the simple API class name, the account, a stable request id and the job
   data. Use the original caller's account. Keep credentials and sessions out of job data.
   Direct submission of a plugin type through `APISubmitLongJobMsg` stays closed.
   Answer the call at once, with the job of `SubmitLongJobReply.getInventory()` as the `inventory` of its event: the
   operation on the page then ends when the job ends, and the list of current tasks shows its progress and offers to
   cancel it. After any other answer the operation has ended, whatever the job does.
2. Declare one concrete Spring bean in the plugin context implementing `LongJob`, annotated with
   `@LongJobFor(APIPlugin_job_probe_ExportMsg.class)`. The same bean handles concurrent jobs.
   Keep per-job state by job UUID. Report progress from the operation's API context with
   `ProgressReportService.reportProgress("33")`. A job of several steps divides its range with
   `splitTaskStage(getTaskStage(), weights)` and names the range of the step that runs with `markTaskStage`, so
   an operation of the platform that the step asks for reports its progress within that range. A step that asks for
   the same operation several times gives each its own range, or the progress goes back every time. For steps side by
   side `markParallelTaskStage` gives one stage, on which each step calls `markSubStage`. Return promptly and
   finish the supplied completion exactly once. The 30-second limit bounds the method call, including its queue time.
   Asynchronous work can outlive the call. Timing out does not interrupt a thread.
   Fail with an error of the plugin's own that has the platform's as its cause: the page shows its text in the user's
   language (`classes/i18n/globalErrorCodeMapping/`). A cancelled job keeps no reason.
3. Override `cancel` if supported. Implement idempotent `resume` to continue interrupted work from
   persisted state. Loading after a switch or node loss uses the normal ownership hash to start waiting
   jobs and resume running jobs. Without resume support, cleanup and failure follow the platform rules.
   A node that stops answers every message its jobs still wait for, with `SYS.1012` or with a failure that comes from
   it, and `ResourceDestinationMaker.isNodeInCircle(Platform.getManagementServerId())` is false from then on. Undo
   nothing in this case and do not complete the job: the other node resumes it.
   The node that stays can be without the database for some seconds when the stopped one held its address. Calls under
   way then come back with `SYS.1000` (`SysErrors.INTERNAL`). That says nothing of the operation: look at the state of the
   resource again and repeat for a limited time, as with `SYS.1012`.
   A user suspension is preserved. Completion from a removed registration is ignored. The plugin must
   stop its own workers when stopped. External side effects need their own idempotency checks.
4. During unload, local unfinished jobs are released. Nodes without that job type leave them unclaimed.
   A permanent uninstall must pass the control tool's in-use check, which refuses it while a job of the plugin has not
   ended. An upgrade is not refused: the new version resumes the job.
   Custom audit handlers and custom API timeout overrides are not supported for these jobs.

### Operation records

The audit list, detail and CSV export can display a label for a plugin's asynchronous API. For example,
`cluster-cpu-baseline.auditApi.org.zstack.plugin.clustercpubaseline.APISetClusterCpuBaselineMsg` in both
`ui/locale/zh-CN.json` and `ui/locale/en-US.json` labels that operation. Use the full message class after
`<plugin-id>.auditApi.`. The class must be in the plugin's lib jar and service configuration under
`org.zstack.plugin.<plugin-id without hyphens>.` Other supported locales can provide a subset of the labels.
The existing display convention applies. Simplified Chinese shows the short API name and description.
Other locales retain the short name. The raw record is unchanged. A missing or unloaded plugin falls back
to the platform's display. These labels do not register APIs, create audit records or grant permissions.

A plugin's API message answered by an event (an asynchronous API) that implements `APIAuditor` names the resource
its call's audit record is kept on; fields marked `@APIParam(resourceType = ...)` give a record per resource too.
Both are registered when the plugin is loaded and dropped when it is unloaded. An `APIAuditor` of a plugin's
synchronous API (one answered by a reply) is never called: such calls are not audited, as the platform's own
synchronous APIs are not. It is called for a refused or failed call too: ask `rsp.isSuccess()` before you read the
event's inventory. What `audit` may answer: a result, the record on that resource (`new Result(null, type)`
keeps the record on resource "" of that type); or null, no record of the auditor for the call (the platform's rule
for an API with an auditor: the call then has only its `@APIParam` resources' records, or none). A throw, a result
without a `resourceType` or whose `resourceUuid` was set to null, an `audit` that does not end within 10 seconds, or a
call that could not be run (its plugin unloaded meanwhile): the call gets the records it would have without the auditor (its
`@APIParam` resources' records, or the record without a resource) and the management node logs `feature
plugin[<id>] failed in APIAuditor: <cause>; the audit of <API class> is written without it`. While a call that
passed the 10 seconds has not ended, every next call of that auditor is answered the same way at once. For an API
answered by an event, the platform's audit and the answer to the API's caller are handled one after the other, in
no fixed order, so an auditor that takes up to its bound of 10 seconds can delay the answer to the caller by as
much. An auditor reads its message and event only: it must not wait on anything (no database, no remote call). An
auditor class needs a public no-argument constructor, else the load fails. `APIMultiAuditor` and `APILongJobAuditor`
are not in the contract.

### A guest command without a guest file

`GuestToolsExecuteCommandMsg` runs a command in a VM through its guest agent. The platform writes the command into a
script file in the guest first, so it cannot run while the disk of the guest is full or read-only. With
`setWithoutGuestFile(true)` the guest's bash reads it on its standard input and nothing is written into the guest. The
answer has the form it has with a file. What differs:

- Before anything is sent it is refused for a Windows guest (`ORG_ZSTACK_GUESTTOOLS_10035`), for more than 131,071
  bytes in UTF-8 (`ORG_ZSTACK_GUESTTOOLS_10036`) and when the agent of the VM's host is too old for it
  (`ORG_ZSTACK_GUESTTOOLS_10034`; reconnecting the host upgrades its agent).
- It is always bash that runs it: a first line such as `#!/usr/bin/python3` is a comment.
- A here-document or here-string in the command (`<<`, `<<<`) is a temporary file in the guest all the same: bash before
  5.1 always writes one to `/tmp`, a later one for more than 64 KiB. Such a command fails while the disk is full, and
  its text is on the disk for a moment.
- The guest agent keeps what it prints in memory and answers with all of it at the end. Keep it below 1 MiB: libvirt
  takes no answer above 4 MiB, and the command has run all the same.
- It has ended when its output is closed. Redirect the output of a process it leaves running, or the answer comes at
  the timeout, as a failure.

```java
GuestToolsExecuteCommandMsg msg = new GuestToolsExecuteCommandMsg();
msg.setVmInstanceUuid(vmUuid);
msg.setPlatform(GuestToolsConstant.VmOsPlatform.Linux.name());
msg.setCommand("df -P / | tail -1");
msg.setWithoutGuestFile(true);
msg.setCommandTimeout(30); // seconds
bus.makeTargetServiceIdByResourceUuid(msg, GuestToolsConstant.SERVICE_ID, vmUuid);
bus.send(msg, new CloudBusCallBack(completion) {
    @Override
    public void run(MessageReply reply) {
        if (reply.isSuccess()) {
            completion.success(((GuestToolsExecuteCommandReply) reply).getResult());
        } else {
            completion.fail(reply.getError());
        }
    }
});
```

The platform does not check the license for this message ("Licensed platform capabilities").

### Another certificate for a listener (contract 1.9)

`APIChangeLoadBalancerListenerMsg` takes `certificateUuid`. The HTTPS listener goes over to that certificate in one step
and is never without one: new connections get the new certificate, open ones go on with the old. From a page whose entry
names the class in `platformActions`:

```ts
await run({
  pluginId: "sample",
  method: "PUT",
  path: `/load-balancers/listeners/${listenerUuid}/actions`,
  body: { changeLoadBalancerListener: { certificateUuid } },
  name: t("change-certificate"),
  resourceName: listenerName,
});
```

- Without the field, and with the certificate the listener has already, nothing changes for its certificate.
- Only the owner of the certificate and the administrator can use it, and only for an HTTPS listener. Anything else is
  refused before something is changed.
- The router tries the certificate before it uses it. If it cannot, because the key belongs to another certificate for
  example, the change fails and the listener keeps the old one. Both routers of a pair and all instances of a dedicated
  load balancer take it or none: the change also fails while one of them is away.
- A platform with contract 1.8 ignores the field and answers with success. A package that sends it needs `>=1.9`.

### Commands on a server over SSH (contract 1.9)

*Reserved, see [Contents](#contents).*

`org.zstack.utils.ssh.Ssh` runs commands on a server that has no agent part of the plugin and copies files there, with
the login the platform has for it. That of an image server stands in `ImageStoreBackupStorageVO`:

```java
Ssh ssh = new Ssh().setHostname(server.getHostname()).setPort(server.getSshPort())
        .setUsername(server.getUsername()).setPassword(server.getPassword())
        .setExecutionTimeout(TimeUnit.SECONDS.toMillis(30));
try {
    SshResult result = ssh.sudoCommand("sh -c " + quoted("mount " + quoted(directory) + " 2>&1")).run();
    if (result.getReturnCode() != 0) {
        return operr("ORG_ZSTACK_PLUGIN_SAMPLE_10003", "cannot mount %s on %s: %s", directory, server.getName(),
                result.getExitErrorMessage() == null ? result.getStdout() : result.getExitErrorMessage());
    }
} finally {
    ssh.close();
}
```

`getStdout()` has what the command printed, its errors too; its lines end with `\r\n`. For a login other than root `sudoCommand` drops the errors
unless the command redirects them itself, as here. Without a connection, or without an answer in time, the reason is in
`getExitErrorMessage()`, which is null otherwise. A script for `shell(…)` passes a first shell: write `\$` for each `$`.

The package holds the password of a server of the platform, so:

- The password goes into `setPassword` and nowhere else: not into a command, a script, a log, a file or the text of an
  error. `SshResult.toString()` has the whole command and what it printed, and the management node's log can have both a
  command and a script.
- The `description` in `plugin.yaml` says that the package logs in to these servers and what it does there.
- Only administrators may start it: list its APIs in `adminOnlyAPIs`.
- Every value in a command is quoted, or it can be a command of its own: `'` around it, and each `'` in it as `'\''`.
- `run()` waits for the server. Call it on a thread of its own (`ThreadFacade`), with `setExecutionTimeout`.

### Secrets

*Reserved, see [Contents](#contents): `secretCommand` (way 3) and settings declared secret (way 4).*

A plugin that keeps a secret a user gives it (a password, a key) keeps it in four ways:

1. In an encrypted column of its own entity, declared as the platform declares its own (`KVMHostVO.password`):
   `@EncryptColumn`, `@Column` and `@Convert(converter = PasswordConverter.class)`
   (`org.zstack.header.core.encrypt.EncryptColumn`, `org.zstack.core.convert.PasswordConverter`). The converter
   follows the global config `enable.password.encrypt` of category `encrypt`: with `LocalEncryption` or
   `SecurityResourceEncryption` it writes the value encrypted with the platform's key and reads it back in clear;
   with `None`, the default, the column holds the value in clear, as the platform's own secrets are then held. A
   plugin asks which holds with `org.zstack.header.plugin.sdk.PlatformEncryptionQuery.storesSecretsEncrypted()`
   (autowired, the platform's bean `PlatformEncryptionQuery`), which answers whether that setting is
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
   plugin's entity is no resource: it declares `@EncryptColumn` as the contract says and is saved and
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
   overwrites the same file and deletes it). With `withoutGuestFile` ("A guest command without a guest file") the
   script is on no disk of the guest and not in its process list. The platform's own API `APIExecuteGuestVmCommandMsg`
   is not changed: its command text is still in the REST request log and its bus log (ZSTAC-93560). For a secret the
   guest must keep, or that must not be on its disk even for the run, use the key exchange: the guest creates a key
   pair and returns its public key (the private key never leaves the guest), the plugin encrypts the secret on the
   management node with it and sends only the ciphertext, and the guest decrypts it where it is used, then destroys
   the key.

   The management node's TRACE line of a call to a KVM host's agent (`json POST [<url>], <body>`, logger
   `RESTFacadeImpl`, whose package ships at TRACE in `conf/log4j2.xml`, so the line is written by default) and the
   error text of such a call that times out (`[Async Http Timeout] ... command: <body>`, logged at WARN and carried
   in the error) print the command as sent with the values of its class's `@NoLogging` fields masked as the bus log
   masks each field's type (`*****` for the plain kind, a `Uri` with only its credential part hidden, so the Ceph
   commands' monitor addresses show as sent, a `LongText` as its first and last ten characters, a `Tag` through the
   tag masking): the fields of the class and those of the objects and lists of objects it holds, by their declared
   types; everything else of the text, the plugins' data included, in its order and as sent (compact JSON, as the
   platform sends it). A command whose class has no such field is printed exactly as before, without being read.
   The bus log, which holds the message with the command, masks these fields only in classes that are `Serializable`:
   give this to the command and to the classes of the objects and lists in it.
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
   `RESTFacade.asyncJsonPost(url, body, logBody, headers, callback, unit, timeout)`: `logBody` gives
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
4. In a setting it declares secret: a global or per-resource setting whose `globalConfig` XML marks
   it `<secret>true</secret>`, of type `java.lang.String` (a platform setting marked so fails the start), with no
   default or value in the package (which would hold them in clear). The administrator sets the value; the declaring plugin reads it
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
   WARN that logs it holds the secret. The value pattern a plugin's XML declares for a setting, secret or
   ordinary (`<validatorRegularExpression>`), checks every value written to it, global or per resource, as a platform
   setting's pattern does; a default, or a global value stored by an earlier version, that does not match fails the
   plugin's load, naming the setting, while a per-resource value stored earlier is checked at its next write (a
   pattern in the platform's own `globalConfig` XML stays unapplied, as before).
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
   submit; it writes a per-resource secret setting through the page channel with `sensitive: true` (see way 2).
   Not covered there, as for every password field: the value as the administrator types it in the browser (its memory and the
   network tab). A plugin's
   global secret setting is set on the global settings page ("Settings on the global settings page"),
   which masks the value in the page server's records too; the page channel has no write path for it. Not
   covered: a plugin's own error or page that echoes the value its administrator just typed; zstack-cli's command
   history (`~/.zstack/cli/command_history`), which keeps each command as typed and strips only `password=`
   parameters, so a secret is set from the plugin's page or through the API, not typed into zstack-cli; the
   uninstall's backup files (the `feature-plugins` folder beside `dump_mysql`'s backups), which hold the store's
   rows as stored (in clear while the platform does not encrypt stored passwords), mode 600, and which the platform
   never deletes; the legacy `POST /zstack/api` controller, which logs and answers a failed request's body with the
   platform's `@NoLogging` fields (passwords) in clear; it masks a secret setting's value and
   nothing else. An uninstall removes the plugin's `PluginSecretConfigVO` rows with its other data (below).

### Page addresses

Keep the menu on a concrete route. Declare a second route in
`ui/routes.json` for links to individual resources. For example:

```json
[
  {"path": "/plugin/example/zones", "module": "./Zones"},
  {"path": "/plugin/example/zones/:zoneUuid", "module": "./Zone"}
]
```

For a package with id `example`, opening `/plugin/example/zones/abc` passes
`{routeParams: {zoneUuid: "abc"}}` to the second module via its React props.
A page can be reused for another address. Read current props when requesting data.

Literal paths win and keep their existing props. A parameter occupies one full segment.
Use distinct names beginning with an ASCII letter followed by letters, digits or underscores.
Use letters, digits, underscores, dots or hyphens in fixed segments. Matching is case sensitive.
No wildcards or optional segments. Multiple matching templates, invalid escapes and decoded
separators show the same fallback as an unavailable page. Query strings stay separate.
Treat parameters as user input. Validate each id and enforce resource access on the server.

An open page stays mounted, with what the user typed, while another plugin is installed, upgraded or
removed. A new package of its own plugin mounts the page anew, and the page goes away
with its package or its route. A change of the license, of the user's rights or of the session takes every plugin
page away until the new state is known. While the file of a part is loading, a sign stands in its place and the rest of
the page can be used.

**Timers and listeners.** The platform ends none of them. Start a timer, a listener on `window` or `document`, an
observer or a connection in an effect, and end it in the function that the effect returns: React calls it when the part
goes, with another tab or page as well as after an upgrade, a disabling or a removal of the package.

```tsx
useEffect(() => {
  const timer = window.setInterval(readAgain, 5000);
  window.addEventListener("focus", readAgain);
  return () => {
    window.clearInterval(timer);
    window.removeEventListener("focus", readAgain);
  };
}, [readAgain]);
```

Start nothing at the top level of a file. The code of a version that was upgraded or removed stays in every page that is
open at that time, and what it started there runs on until the user loads the page again. To repeat a query use
`pollInterval` of `useFeaturePluginQuery`, which ends with the part.

### Cloud page components

For a menu entry in `ui/menus.json`, set the optional `"iconKey": "shield"` to a name in
the shell's local icon registry. Use a lowercase letter followed by up to 63 lowercase letters,
digits or hyphens. Missing, invalid and unknown keys use the default plugin icon. Never supply
an image URL or inline markup. Keep the original route and permission checks.

Look up names in `packages/icon/src/icons-mapping.ts` in zstack-ui-next. Put the menu
title key in both `locale/zh-CN.json` and `locale/en-US.json` in the UI project.
Check both languages, verify the destination on click and collapse the sidebar to
check the icon on its own.

#### Public page toolkit v1

A new Cloud remote takes its components from `@zstack/design-biz-cloud/feature-plugin-v1`.
Keep the existing workspace dependencies on `@zstack/design-biz-cloud` and `@zstack/mf-hub`.
In `rsbuild.config.ts` import `{ featurePluginShared, featurePluginUsedExports }` from `"@zstack/mf-hub"`. Pass
`shared: featurePluginShared` to the existing `pluginModuleFederation` call and add `featurePluginUsedExports` to
`plugins`: the build then writes down what the page takes of the toolkit. The mf-hub of a Cloud UI with toolkit 1.8.0 or
older does not have it and the build would stop there: leave it out when you build against that one. Keep the remote
name, exposes, asset prefix and routes; `check` refuses an entry whose `module` the remote does not expose. Import the
components from the v1 entry in the example below.
It uses the shell's implementation without a local fallback.

**Check the host before publishing a new page.** The management contract and the UI
toolkit are checked separately. Build the shell and remote with the same released
mf-hub. The generated shell manifest advertises the toolkit version. The remote's
shared entry requests a compatible version, for example `>=1.6.0 <2.0.0` for the
toolkit with `Pagination`. Use numeric comparisons separated by spaces. Leave
the manifest generation to mf-hub. When adding a public component, bump the toolkit
version there and verify the new export in the built shell. Remotes without a
version requirement continue to use their original behavior.

A page that uses a name of contract 1.8 asks for the toolkit that has it, in `rsbuild.config.ts`:

```ts
const TOOLKIT = "@zstack/design-biz-cloud/feature-plugin-v1";

shared: {
  ...featurePluginShared,
  [TOOLKIT]: { ...featurePluginShared[TOOLKIT], requiredVersion: ">=1.8.0 <2.0.0" },
},
```

Roll out the compatible management code, zstack-ctl and Cloud UI to **all** nodes
before installing a package built against the new components. The control tool
checks the local shell before installing. During API installation each running
peer previews the change and rejects an incompatible replacement before removing
the old copy. The initiating node still uses the standard undo on peer failure.
A manual reconcile or a node starting later follows the desired state and may
remove an incompatible copy. For slots with a minimum toolkit version, reconcile
rechecks that minimum even when only the shell changed. It reads the installed
plugin's slots or the matching package. If neither is readable, an unchanged
digest keeps its previous behavior. Restore the package before relying on this check.
Check offline nodes before bringing them back, and
roll back dependent plugins before downgrading the shell. Older control tools
cannot enforce this check. Test the installed page in the browser as well.

The v1 entry exposes these runtime names. Keep feature-specific rendering and calculations in the package.

- Layout and files use `FeaturePluginPageLayout`, `FeaturePluginToolbar`, `FeaturePluginStack`,
  `FeaturePluginText`, `FeaturePluginTable` and `FeaturePluginFileInput`, for several files at once
  `FeaturePluginMultiFileInput`: it hands over every choice, the page keeps and shows the list.
- `Progress` and the type `ProgressProps` use the Cloud design library. Keep the
  text summary visible. Supply a localized `aria-label` and a value from 0 to 100. For an
  unknown total use `indeterminate`. The plugin decides which rows have finished
  and keeps failed counts visible even when the batch reaches 100%.
- `FeaturePluginTableSelector` uses the same column definitions for a multi-select drawer.
  Pass `rows`, `columns`, `getRowId`, `getRowLabel`, `title`, `value` and `onChange`.
  Optional `onOk` receives the original records. Cancel discards draft changes. Use
  stable IDs across pages. The package owns filtering, data fetching and any follow-up action.
  Supply `open` and `onOpenChange` for a controlled drawer, with `renderTrigger={false}`
  for an external trigger. Numeric `drawerWidth` is capped at the viewport width.
- Forms and actions use `Button`, `Checkbox`, `CheckboxGroup`, `Dropdown`, `Input`, `InputPassword`,
  `Label`, `MultiSelect`, `Pagination`, `PopoverConfirm`, `RadioGroup`, `RangePicker`, `Select`, `Switch` and `Textarea`.
- For a server-paged table use the Cloud `Pagination` control in a `FeaturePluginToolbar`.
  Pass `pagination={{ pageIndex, pageSize }}`, the React state setter as `setPagination`,
  and the total matching the same authorized filters as `count`. Fetch one page with
  `start = pageIndex * pageSize` and `limit = pageSize`. Do not slice the rows again.
  Hide the size selector for fixed limits with `showSizeChanger={false}`. Reset the page
  index to zero when applying a filter. Only clamp to the last page on a successful count.
  Leave retry available if a read fails. The shell must export Pagination on every node
  before a package imports it. Older packages keep their existing pagination behavior.
- For exact address filters, use `isLiteralIp(value)` for a single IPv4 or IPv6 address.
  Keep optional blank filters empty. Check the draft on both Enter and click before
  changing the applied filters or page. Use `Input` with `aria-invalid` and a translated
  `Alert` explaining that the previous results remain visible. Keep an invalid filter,
  a failed read and a successful empty list distinct. Validate direct API calls separately.
- Feedback and navigation use `Alert`, `InlineStatus`, `Link`, `Loader`, `Spin`, `Text`, `DetailLink`,
  `globalToast`, `Dialog`, `DialogBody`, `DialogContent`, `DialogDivider`, `DialogFooter` and `DialogHeaderLarge`.
  `HelperDoc` opens a page of the platform's help: `<HelperDoc path="ZStack_User_Guide_0085.html" />`.
  This needs toolkit 1.7.0: request it with `requiredVersion: ">=1.7.0 <2.0.0"` as described below.
- Queries and helpers use `FeaturePluginApiError`, `useFeaturePluginAction`, `useFeaturePluginQuery`,
  `useFeaturePluginRead`, `FeaturePluginResourceFilter`, `useServerTime` and `useTime`.
- A cell that reads a value for its row uses `FeaturePluginColumnCell`, which asks once for all rows of the page:
  "Columns of a list" below. This needs toolkit 1.9.0: request it with `requiredVersion: ">=1.9.0 <2.0.0"`.
- For an Excel download call `downloadFeaturePluginXlsx(fileName, headers, rows)` with the
  package's own rows as strings. The platform's data export writes a one-sheet `.xlsx`, the
  header row first and every cell as text, so a value such as `=1+1` is not a formula. Every
  row has the width of the header row, and a cell holds at most 32767 characters. A table has at
  most 500,000 cells (rows times columns): the page server writes it in one go, and every user
  waits meanwhile. The call rejects with the platform's refusal and then downloads nothing. Show
  the message of the error: for a table that is too large it says, in the user's language, to
  narrow the range. The download belongs to the
  user's session and expires after an hour like the native exports. This needs toolkit 1.6.2:
  request it with `requiredVersion: ">=1.6.2 <2.0.0"` on the v1 entry of `featurePluginShared`.
  For CSV keep `formatCsv` and `downloadCsv` of `@zstack/utils` in the package.
- `useFeaturePluginImageUpload` sends a file as an image: "Sending a file as an image" below.
- Use type-only imports for `FeaturePluginTableColumn`, `FeaturePluginApiParams`, `FeaturePluginApiRequest`,
  `FeaturePluginCellProps`, `FeaturePluginColumnCellProps`, `FeaturePluginFilterProps`, `InlineStatusSemantic`,
  `MultiSelectOption` and `TreeMoveEvent`.

- For what the platform's own pages show use `gql`, `useFeaturePluginListQuery` and `useFeaturePluginListRead`.
  Keep the document in the plugin. It is a query with any one field of the platform's page server,
  a list, `vmInstance(uuid: …)` or `CPUList(hostUuid: …)` for example, and any selection of that field, fragments
  included. The fields `featurePlugin…` have functions of their own. The session of the user answers: a tenant reads
  what a page of the platform would show them. Use the existing `useFeaturePluginQuery` and `useFeaturePluginRead` for
  REST reads.
- `useFeaturePluginAccount()` returns `{ accountUuid }`: the account the signed-in user works with, in a
  project that of the project, for a list that takes it as a condition. It is empty as long as nobody is signed in.

```tsx
import { gql, useFeaturePluginListQuery, useFeaturePluginListRead }
  from "@zstack/design-biz-cloud/feature-plugin-v1";

const query = gql`
  query machines($start: Int, $limit: Int) {
    vmInstanceList(start: $start, limit: $limit, replyWithCount: true) {
      total
      list { uuid name }
    }
  }
`;
type Machines = { vmInstanceList: { total: number; list: { uuid: string; name: string }[] } };

function useMachines() {
  const page = useFeaturePluginListQuery<Machines>(query, {
    variables: { start: 0, limit: 100 },
  });
  const read = useFeaturePluginListRead();
  return { page, readPage: (start: number) => read<Machines>(query, { start, limit: 100 }) };
}
```

A list of what the user's own account has needs the account. Read once there is one:

```tsx
const query = gql`
  query ownImages($extraConditions: [Condition!], $limit: Int) {
    imageList(type: MINE_RESOURCE, extraConditions: $extraConditions, limit: $limit, replyWithCount: true) {
      total
      list { uuid name }
    }
  }
`;
type Images = { imageList: { total: number; list: { uuid: string; name: string }[] } };

export function useOwnImages() {
  const { accountUuid } = useFeaturePluginAccount();
  const read = useFeaturePluginListRead();
  const [images, setImages] = useState<Images["imageList"]>();
  useEffect(() => {
    if (!accountUuid) return;
    let current = true;
    read<Images>(query, { extraConditions: [{ key: "accountUuid", op: "eq", value: accountUuid }], limit: 100 })
      .then((data) => { if (current) setImages(data?.imageList); }, () => { if (current) setImages(undefined); });
    return () => { current = false; };
  }, [accountUuid, read]);
  return images;
}
```

A page of `useFeaturePluginListQuery` exposes `data`, `loading`, `error` and `refetch()`. Supply `pollInterval` in
milliseconds for periodic refresh. Neither read is answered from a cache; the function rejects with
`FeaturePluginApiError` on failure. Validate page completeness before exporting. Keep the platform's existing
permission declarations and visibility checks. Never share a whole Apollo client with the plugin.

Ask for the `uuid` of every object in the selection, also of one inside another: without it the browser drops the
answer. The page server narrows some lists down for the page that uses them, without an error: the rule sets and rules
of a VPC firewall come without the direction `local`, a list of VMs takes only the first of two conditions `hostUuid`.
A test with an answer of one's own does not show this. Compare each question once with what the management node has, on
a running platform and with objects of every kind the part is made for.

The queries of the platform's own pages are no interface. A remote that binds `@apollo/client` or `@zstack/gql-cloud` at
run time is refused by the packer, whatever contract the package asks for; the message names the functions of the
toolkit to use. A document that is copied from `@zstack/gql-cloud` when the remote is built stays allowed.

The packer and zstack-ctl inspect the shared modules declared in `ui/remote/mf-manifest.json`.
Only React (`react`, `react/jsx-runtime`, `react-dom`), react-intl and the v1 entry may be shared.
`featurePluginShared` takes the three React entries from the shell with no bundled fallback, so the remote carries
no React of its own. Each React entry must request a version range. The packer requires the range to contain
React 19.3.1, the React of the 5.7.0 shell. zstack-ctl checks it against the installed shell before installing
(`ui-shared: react requires ..., local Cloud UI provides React ...`) and refuses a remote sharing
`react/jsx-runtime` on a shell that does not provide it. Shells share the JSX runtime from toolkit 1.6.2, so
`featurePluginShared` requests the toolkit at `>=1.6.2 <2.0.0`.
Use each at most once as a singleton. Use the public read hooks for data. Do not import
the host's Apollo client or its private stores into a new remote.
This checks module names. The packer also looks up each name that the page takes of the toolkit in the list of the lowest
contract (`ui-export`). It reads the names out of the built scripts and, with `featurePluginUsedExports`, takes those the
build itself wrote into `usedExports` of `ui/remote/mf-stats.json`:

- A file without a name that the scripts take is refused: it is of another build. Build the page again.
- Where the packer cannot read a script, because a later build tool writes it another way, the names of the build are
  enough.
- The names taken of React and react-intl are compared with nothing, as the platform has no list of them. The version
  ranges above stand for them.
- A build that cannot tell the names says so in one line, leaves them out and goes on. Then the scripts alone count, as
  for a page built without this step. Such a package stays valid; add the step with the next version of the page.

Run the page in a browser. The manifest cannot validate every bundled dependency or the plugin's business logic.

A style file of the package applies to the whole page, the platform's own parts included: start each of its selectors
with a class of the plugin's own. The shell builds the styles before the package is installed, so it cannot scan
utility classes added by a new package. The packer refuses a class of a constant `className` that the platform does not
have (`ui-style`); one put together at run time it does not see. The changed-source check flags arbitrary grid templates
such as `grid-cols-[1fr_auto]` in literal JSX `className` strings. A matching rule from another page can disappear when
that page changes.
Prefer `FeaturePluginToolbar` or `FeaturePluginStack`. If a grid is needed, use the existing grid
layout with an explicit `gridTemplateColumns` or `gridTemplateRows` style. Verify the page using
the released shell CSS without any extra styles from the test harness.

For example, given localized labels, a file handler and a page of records with stable ids:

```tsx
import {
  FeaturePluginPageLayout, FeaturePluginFileInput, FeaturePluginTable,
} from "@zstack/design-biz-cloud/feature-plugin-v1";

type RecordRow = { id: string; name: string };
function Records(props: {
  labels: { title: string; choose: string; name: string; empty: string };
  onFile: (file?: File) => void;
  rows: RecordRow[];
  loading: boolean;
}) {
  const { labels, rows, loading, onFile } = props;
  return (
    <FeaturePluginPageLayout title={labels.title}>
      <FeaturePluginFileInput label={labels.choose} accept=".csv" onChange={onFile} />
      <FeaturePluginTable rows={rows} loading={loading} empty={labels.empty}
        getRowId={row => row.id}
        columns={[{ id: "name", header: labels.name, cell: row => row.name }]} />
    </FeaturePluginPageLayout>
  );
}
```

The table displays the supplied rows. Keep filtering, ordering and paging in the package.
Set a column's optional `size` in pixels when it needs more room than adjacent columns.
For a detail panel, pass its record id as `activeRowId` and clear the id when the panel closes.
This highlights the row without enabling selection or changing the query. For a long series
set `height={384}` to scroll inside the table under a fixed header. Omit both props for an
ordinary table. Test a narrow viewport, a zero value and missing samples as separate cases.
Use `FeaturePluginToolbar` for wrapping controls, `FeaturePluginStack` for vertical spacing and
`FeaturePluginText` for status text. File selection alone sends no bytes. Validate the file in
the package, cancel stale reads on replacement and reset the preview when cleared (`undefined`).

`FeaturePluginMultiFileInput` hands over the files of one choice, the page adds them to its list:

```tsx
const [files, setFiles] = useState<File[]>([]);
return (
  <>
    <FeaturePluginMultiFileInput label={label} accept=".iso" onChange={(chosen) => setFiles((all) => [...all, ...chosen])} />
    {files.map((file, index) => <FeaturePluginText key={index}>{file.name}</FeaturePluginText>)}
  </>
);
```

Use the shared `Button` with `variant="subtle"` for secondary actions such as adding a filter
or expanding details. Set `type="button"` inside a form and bind `aria-expanded` to the open
state of a disclosure. Use `DetailLink` for resource navigation. Check the rendered control
next to its native counterpart in both themes, including hover and keyboard activation.
Keep colors and type sizes in the shell.

While editing, run ESLint from the zstack-ui-next root on the page file, for example
`node_modules/.bin/eslint packages/products/cloud/feature-plugins/security-group-hits/src/hit-log-page.tsx`.
To check committed changes through HEAD, run `bun scripts/check-changed-lint.ts --base <base-revision>`.
For Cloud feature plugins the changed-source check rejects raw `table`, `input`, `button`,
`select` and `textarea` elements. In changed production JS, JSX, TS and TSX files it also
checks direct JSX style objects and variables typed as `CSSProperties` or `React.CSSProperties`.
Use `FeaturePluginText` for secondary and error text. A legacy package that must run on
a shell without the toolkit can use the existing Cloud classes `text-sm text-neutral-700`
and `text-sm text-danger-600` after verifying them on each supported shell.

The check flags a numeric or pixel `fontSize` and hexadecimal text `color` in those objects.
It does not cover dynamically computed styles, external stylesheets or every possible
alias. Oxlint alone skips these ESLint checks. Compare the rendered page with a native page, including collapsed navigation,
empty rows, long values and narrow windows.

**UI exports by contract.** `check` (and so `build`) refuses a package whose built remote reads a name that the
UI of its lowest declared contract does not export, for example
`ui-export: FeaturePluginTable of @zstack/design-biz-cloud is not in the UI of contract 1.8`. Import what that UI
has, or raise `requires.contract`. The names are in `ui-exports.txt`, a list for each contract from 1.8 on. A
contract without a list is held to the newest list before it, one older than 1.8 to the 1.8 list. Only `@zstack`
modules the shell shares are covered, not third-party ones or `@zstack/components`, whose exports are computed when it
loads.

Refresh the list when a UI release is shipped for a contract, from the shipped archives, never from the UI source.
Give every release that serves the contract, as only names all of them export are kept:

```
python3 build/feature-plugin/zpkg_tool.py gen-ui-exports --contract 1.9 \
  --platform-war <the unpacked war of a platform of that contract> \
  --ui <one release>/zstack_ui.tgz <the next release>/zstack_ui.tgz
```

The command replaces the lines of that contract, with those of the names of lists and pages, which it reads by the rules
in the war. A removed name in the diff breaks installed plugins.

Check that every serving shell provides these exports before upgrading the package. A management
node contract check alone does not establish UI compatibility. On rollback restore dependent packages
first. Existing custom tables keep their own markup until migrated.

### Page slots

A UI part puts its remote modules into platform pages by `ui/slots.json`: entries `{slot, resource, module,
title}`, `title` a message id of its locale files. A page renders the module in a place of its own, inside an error
boundary: a module that fails to load or throws breaks only its own tab, cell, item or field, which shows the
load-failed text. The platform's slots:

| slot | resource | page | the module gets | what the page does |
| --- | --- | --- | --- | --- |
| `detail.tab` | every name with a detail page, such as `Host` and `VmInstance`; `HaStrategic` (1.9) | the resource's detail page | `{resourceUuid, resource}` | adds one tab per slot, labelled `title` ("Detail pages") |
| `list.column` | `SecurityGroupRule` | security group detail, the rules tabs | `{resourceUuid, resource, pageUuids, refreshCount}` | appends one column per slot, headed `title` |
| `list.column` | `Host.VmInstance` | host detail, related virtual machines | `{resourceUuid, resource, parentUuid, pageUuids, refreshCount}` | `parentUuid` identifies the host. Cells share a read-only array of unique VM UUIDs for the current page. Use it to batch requests and discard results when the page or parent changes. |
| `list.column` | `VmInstance` | main VM list (excluding selectors, vCenter and custom queries) | `{resourceUuid, resource, pageUuids, refreshCount}` | Shares read-only, unique UUIDs across cells on the current page for batched lookups. The plugin handles display. |
| `list.column` | every other list that takes one, such as `Volume` and `Cluster.Host` | the list | `{resourceUuid, resource, parentUuid?, pageUuids, refreshCount}` | the same. `parentUuid` is the object on whose page the list stands. |
| `list.column` with the name of a column as `module` | every list that takes a `list.column` | the list, and where the list can do it its export | no page code | the platform draws the texts of the plugin's server part ("Columns of a list") |
| `detail.field` | every name with a detail page, such as `VmInstance` and `Cluster`, but `GpuDeviceSpec`, `VGpuDeviceSpec`, `Organization` and `Tag` | the resource's detail page, basic information | `{resourceUuid, resource}` | adds one field per slot, labelled `title` ("Detail pages") |
| `form.field` | `ResizeRootVolume` | a VM's root volume resize dialog; the volume list's resize dialog on a root volume | `{resourceUuids, resources, onChange(systemTags)}` | renders the field under the size field; adds the tags it reports to the `systemTags` of every call |
| `form.field` | `ResizeDataVolume` | the volume list's resize dialog on a data volume; the block volume expand dialog | the same | the same |
| `form.field` | `CreateVmInstance` | the create-VM page: its standard tab, at the end of the base configuration step, and its quick tab, after the image and offering card | `{resourceUuids: [], resources: [], values: {imageUuid, imageFormat, platform, count, rootDiskOfferingUuid, rootDiskSize}, onChange(systemTags)}` | renders the field after the step's own fields; adds the tags it reports to the `systemTags` of the create call |
| `form.field` | `CreatePrimaryStorage` | standard primary storage creation | `{resourceUuids: [], resources: [], values: {type, zoneUuid}, onChange(systemTags)}` | adds options to the form |
| `form.field` | `CreateL2Network` | new L2 network creation page | `{resourceUuids: [], resources: [], values: {zoneUuid, type, vSwitchType, clusterUuids}, onChange(systemTags), onSubmitted}` | appends optional tags after native tags |
| `form.field` | `CloneVmInstance` | clone VM dialog | `{resourceUuids, resources, onChange(systemTags), onSubmitted}` | source VM context, optional VM tags |
| `form.field` | `DeleteIAM2Project` | delete project confirmation | `{resourceUuids, resources}`, display only. The page ignores tags and submission callbacks. A required field is refused. |
| `form.field` | `CreateVolume`, `CreateImage`, `CreateHost`, `CreateCluster`, `CreateFlatNetwork`, `CreateVpcNetwork`, `CreateSecurityGroup`, `CreateVip`, `CreateEip`, `CreateLoadBalancer`, `CreateListener`, `CreateInstanceOffering`, `CreateDiskOffering`, `CreateBackupJob` | the page that creates the resource ("Creation forms") | `{resourceUuids: [], resources: [], values, onChange(systemTags), onSubmitted}` | adds the tags it reports to the `systemTags` of the create call |
| `form.field` with `"required": true` (reserved) | every resource of `form.field` | the same forms | the same, with `onChange({valid, systemTags})` | the form cannot be submitted before all required fields report valid |
| `form.variant` (reserved) | `CreatePrimaryStorage` | standard primary storage creation, provider selector | `{zoneUuid, value, onChange}` | offers an external storage provider |
| `list.toolbar` | every list, such as `VmInstance` and `Snapshot` | the list | `{ query, loading, parentUuid? }`, `parentUuid` on the page of another object | adds a control alongside the native tools |
| `list.action` | every list with a batch menu, such as `VmInstance` | the list | on a page of the plugin: the `state` `{resource, selectedUuids}` of its address; in place: `{resource, selectedUuids, parentUuid?, close, refresh}` | adds a button to the batch menu, for one or more chosen rows, and to the menu of each row, for that row alone; since 1.10 also to 更多操作 of the object's own page. It opens the page whose route has the same `module`. A `module` without a route is drawn in place: the component brings its dialog, calls `close` when it is done and `refresh` after a change. |
| `dashboard.card` | `Dashboard` | home page, chosen by the user in the edit mode | `{}` | offers a card with the title |
| `dashboard.card` | `Tenant` | monitor screen of an account or a project | `{}` | adds the card, on the white ground and with the text color it has on the home page |
| `dashboard.card` | `Monitor` | the administrator's monitor screen (1.9) | `{}` | adds the card under the platform's screen, as on `Tenant` |
| `dashboard.card` | `Inspection` | the inspection page 一键巡检 (1.9) | `{}` | adds the card under the content of the page; it has no part in the score and the report |
| `dashboard.card` with the module `count` | `Dashboard`, `Tenant`, `Monitor` (1.9) | the same pages | no page code | the platform counts and draws ("Cards that count") |
| `console.action` with a module `./Name` | `VmInstance` | console of a VM | `{uuid, title, trigger}` | a button of its own that opens the plugin's window |

`list.filter`, `action.hide`, `field.hide`, `column.hide`, `setting.hide`, `globalConfig.field` and a `console.action` that
names an action of the platform take no page code: [Selecting native controls](#selecting-native-controls).

Packages to copy from, in zstack-ui-next `packages/products/cloud/feature-plugins/`: `bond-port-status` (`detail.tab`),
`network-node` (`detail.field`), `security-group-hits` (`list.column` with a button of its own; a cell that only reads a
value: the example in "Columns of a list"), `snapshot-csv-export` (`list.toolbar`),
`guest-partition-grow` (`form.field`), `mn-health` (`dashboard.card`) and `console-send-file` (`console.action`).

**Cards of the other pages (contract 1.9).** `Monitor` is the screen of an administrator, `Tenant` that of an account or a
project. The platform's part of the administrator's screen stays as high as the window: the cards follow when the user
scrolls. `Inspection` takes page code only (`./Name`), before, during and after an inspection. On `Monitor` and `Tenant`
the platform asks the numbers of counting cards again every 30 seconds; a card with page code renews its own, for
example with `pollInterval`.

```json
[{"slot":"dashboard.card","resource":"Monitor","module":"count","title":"bare-metal.nodes","count":{"lists":["BareMetalNode"]}},
 {"slot":"dashboard.card","resource":"Inspection","module":"./VolumeLocks","title":"volume-locks.card"}]
```

**Names of lists and pages.** `list.toolbar`, `list.action`, `list.column`, `list.filter`, `detail.tab`,
`detail.field`, `globalConfig.field` and `action.hide` take the lists and detail pages of the whole platform as
`resource`: `Cluster` is the list of clusters and the detail page of a cluster, `Cluster.Host` the list of hosts inside
that page. The lines `1.8 <slot> <names>` of `ui-exports.txt` say which names a slot takes, with `<name>/<key>` for the
buttons and search fields of the platform `action.hide` and `list.filter` choose from, the line `1.8 export` which
lists put a plugin's column into their export, the line `1.8 count` which lists a card can count, the line `1.8 list.defaultOrder` which lists open in the order of a plugin's setting. A name keeps its
meaning; a later contract may add names. The build refuses a name that the UI of the lowest declared contract does not
have, `ui-slot: detail.tab HaStrategic requires contract >=1.9`. The installation refuses one that the installed Cloud UI
does not have, and a node whose Cloud UI was put back to a release without the name does not load the plugin.

**Detail pages.** A `detail.tab` stands after the page's own tabs. It starts when the user opens it and ends when the
user opens another tab. In the address of a page that keeps its open tab there, it is `tab=plugin.<id>`; a further tab
of the same package with the module `./Name` is `tab=plugin.<id>.Name`. A `detail.field` stands below the last field of
the page's first card, the basic information. Both are on the page only, not on a detail that opens in a dialog or a
drawer. A deleted VM shows no tab of a plugin.

**A page without an object (contract 1.9).** `HaStrategic` is the settings page 高可用策略. It takes a `detail.tab` after
its own tabs, for settings that belong to high availability. The page is about no single object: `resourceUuid` is an
empty string and there is no `resource`. It has tabs only while high availability is enabled as a whole.

**What a part gets.** The page hands a module these props and nothing else:

| part | props |
| --- | --- |
| cell of a list, `list.column` | `resourceUuid` and `resource`: the object of the row. `pageUuids`: the UUIDs of the rows on the page. `parentUuid`: the object on whose page the list stands. `refreshCount`, `refresh` |
| tab or field of a page, `detail.tab`, `detail.field` | `resourceUuid` and `resource`: the object of the page. `refresh` |
| button in the menu of a list, of a row or of a page, `list.action` | `resource`: here the name of the list. `selectedUuids`: the UUID of one object or of several. `parentUuid`. In place also `close` and `refresh`; a page of the plugin finds the first three in the `state` of its address |
| control above a list, `list.toolbar` | `query`: the request of the list with `start`, `limit`, `conditions`, `sortBy`, `sortDirection` and on some lists other values. `variables`: the rest of the request. `loading`, `parentUuid`, `refresh`. Where the part can filter the list, `filterCondition` and `setFilterCondition` |
| field of a form for objects that exist: `CloneVmInstance`, `ResizeRootVolume`, `ResizeDataVolume`, `DeleteIAM2Project` | `resourceUuids`. `resources`: the objects the form was opened on. `onChange`, `onSubmitted` |
| field of a form that creates something | `resourceUuids` and `resources`, both empty. `values`: the choices made so far, each a text, a number, true or false, or a list of texts. `onChange`, `onSubmitted` |
| provider in a form, `form.variant` | `zoneUuid`, `value`, `onChange` |
| part in the place of a native one, `replace.block` | `inputs`, `onChange` |
| button in the console, `console.action` with `./Name` | `uuid`, `title`, `trigger` |
| card, `dashboard.card` | nothing |
| page of the plugin | nothing; where its address has parameters, `routeParams` |

An object in `resource` or `resources` has `uuid`, `name`, `state` and `status`, and these fields besides:

| part | fields |
| --- | --- |
| `VmInstance` in a `detail.tab`, a `detail.field` or a `list.column` | `architecture`, `clusterUuid`, `platform`, `systemTag.antiSpoofing`, `systemTag.vmDriver` |
| `CloneVmInstance` | `architecture`, `cpuNum`, `host.name`, `hostUuid`, `hypervisorType`, `lastHost.name`, `lastHostUuid`, `memorySize`, `platform`, `zoneUuid`, of each of the `vmNics` the `l3NetworkUuid`, of each of the `allVolumes` the `size`, the `type`, `primaryStorage.type` and `primaryStorage.uuid` |
| every other | none |

A field that the object does not have is null or missing. The rest of what the platform's pages load changes with every
release: read what else you need with `useFeaturePluginListRead` or from the plugin's server part, with the usual
permission checks there. `resourceUuid` is always set but on `HaStrategic`; check `resource` before you read it. On the
page of a snapshot group `resource` is one snapshot of the group; up to m35 `resourceUuid` and `parentUuid` are the word
`detail` there when a list has opened the page, so find the group by that snapshot, `resource.uuid`.

Platforms up to m35 (build 944) hand over more: the whole row for `Host`, `Host.VmInstance`, `VmInstance`,
`SecurityGroupRule`, `IAM2Project` and `Cluster` and in the four forms for objects that exist. Do not use it, later
platforms do not hand it over.

**A part in the place of a native one (reserved).** `replace.block` puts a module in the place of one part of a page.
Such a package is made together with the platform: `inputs` belongs to the page and can change with a release, so the
package is built and tested again for each release it is used on.

| `resource` | `inputs` | the value for `onChange` |
| --- | --- | --- |
| `L2Create.nicPicker`, the NIC when an L2 network is created | `options`: `{value, label}`, both the name of a NIC. `value`: the name chosen, or `""`. `disabled`. `clusterUuids` | the `value` of an option, or `""` |
| `PerformanceAnalysis.exportFilters`, the choice of metrics in the export of the performance analysis | `metrics`: for the name of a metric the values chosen. `metricOptions`: `{metric, label, thresholdUnit?, thresholdStatistic: "average"}`. `valueOptions`: `{value, label}` for `average`, `top` and `low`. `performanceFilters`: `{metric, symbol, value}`. `symbols`: `GreaterEqual`, `LessEqual` | `{metrics, performanceFilters}` in the same form, at most one filter for a metric |
| `Directory.siblingOrder`, the order of the VM directories of a zone | `nodes`: every directory as `{id, name, parentId}`. `zoneUuid`. `move`: `{dragIds, parentId, index}` after the user has moved one | `{nodes, ids, draggable}`: the same `nodes`, the ids of all in the new order, each at a place of its own siblings, and whether the user can move them |

`inputs.controlProps` holds the id, the class and the `aria-` attributes of the native control: give them to yours. The
page refuses any other value. Its own part stays when two packages replace the same one, when the file has not come
after five seconds, and when the module throws.

A package with a page part needs Cloud UI toolkit 1.8.0 or later in the 1.x series: the installation refuses it on
an earlier shell. A node syncing a desired version it cannot load can remove
the previous local copy. Keep the previous package available and roll back the plugin
before reverting the UI. Enforce business constraints on the server for all clients.

A `console.action` with a module `./Name` draws its button with the given `trigger` and brings the window
itself. `uuid` is the VM of this console.

```tsx
export default function SendDisc({ uuid, title, trigger }: {
  uuid: string;
  title: string;
  trigger: (title: string, open: () => void, icon?: string) => ReactNode;
}) {
  const [visible, setVisible] = useState(false);
  return (
    <>
      {trigger(title, () => setVisible(true), "cd")}
      {visible && <DiscWindow vmUuid={uuid} onClose={() => setVisible(false)} />}
    </>
  );
}
```

`icon` is a name from the platform's icon set, `plugin` when it is left out. A click asks first whether the same version
of the package is still installed and opens nothing otherwise. Unlike a native action, which needs its page right and a
suitable guest, the button stands in the console of every VM; the window says when it cannot work on this one.

**Buttons in the header of a page (contract 1.10).** The platform puts the buttons that a `list.action` adds to the menu
of a row into 更多操作 of the object's own page as well, behind its own; a package declares nothing for it. The button gets
the one object of the page, with the same right and the same window as in the list. After a `refresh` the page is read
again once the window is closed, and when the object is gone the user comes back to the list. The menu of another object
on the page and the page of a deleted object have no such button. A page without 更多操作 has none either. On 1.9 the
button stands in the list alone.

A `list.action` whose module has no page brings its dialog in the same way. It gets the rows that were chosen at the
click, or the one row whose menu was used. An entry `{"slot":"list.action","resource":"Volume","module":"./CheckVolumes","title":"sample.check"}` has the
component:

```tsx
export default function CheckVolumes({ selectedUuids, close, refresh }: {
  selectedUuids: string[];
  close: () => void;
  refresh?: () => Promise<void>;
}) {
  const intl = useIntl();
  const run = useFeaturePluginAction();
  const [sending, setSending] = useState(false);
  const start = async () => {
    setSending(true);
    try {
      await run({
        pluginId: "sample", method: "POST", path: "/sample/checks",
        body: { params: { volumeUuids: selectedUuids } }, name: intl.formatMessage({ id: "sample.check" }),
      });
      close();
      await refresh?.();
    } catch {
      setSending(false); // the platform has told the user why; the dialog stays open
    }
  };
  return (
    <Dialog open>
      <DialogContent aria-describedby={undefined}>
        <DialogHeaderLarge title={intl.formatMessage({ id: "sample.check" })} setVisible={close} />
        <DialogBody>{intl.formatMessage({ id: "sample.check.text" }, { count: selectedUuids.length })}</DialogBody>
        <DialogFooter>
          <Button type="button" disabled={sending} onClick={start}>
            {intl.formatMessage({ id: "sample.check.start" })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
```

Call `close` and `refresh` in one step, in either order, as above. When the list stands on a detail page, that page is
read again, too, as soon as the change is reported and the dialog is closed; the first builds of 1.9 read only the list
again.
At the end of a job call only `refresh()`: it reads again what the dialog was opened from, if that is still there, and the
rows chosen since stay chosen (the first builds of 1.11 read nothing once the dialog is closed). A `close()` that comes
late closes the window that is open on the list by then, which may be another one.

Add `"required": true` to a `form.field` for an input the user must complete. The field component owns
the input and explains validation errors.
For example, a resize confirmation can report the current checkbox state.

```tsx
useEffect(() => {
  onChange({ valid: checked, systemTags: [] });
}, [checked, onChange]);
```

Report `onChange({valid: false, systemTags: []})` when an input becomes invalid. Report
`onChange({valid: true, systemTags: [...]})` once the user completes it. An empty array is
valid for a confirmation without tags. A declared required field that is still loading or
fails to load keeps submission disabled. A failed catalog request without any known
field leaves the native form available. Only valid reports contribute tags. A `form.field` without
`"required": true` calls `onChange(tags)` with a list of texts; anything else counts as no tags.

An answer belongs to the values it was given for. When `values` or `resources` change, the component of a required
field stays on the page and gets the new ones with a new `onChange`. Until it calls that one, the field counts as
unanswered and holds the submit. The effect above answers again by itself, because it depends on `onChange`, and what
the user entered stays. If an answer is good for one choice only, for example for one image, take it back when that
choice changes: `useEffect(() => setChecked(false), [values.imageUuid]);`.

In the clone dialog, the resource is the source VM. Report only server-supported
VM system tags. The field applies to the entire clone request, including multiple
copies. Disk tags and network settings stay under the native dialog's control.

**Creation forms.** On these pages `values` holds what the user has chosen so far.

| Resource | Page | Names in `values` |
| --- | --- | --- |
| `CreateVolume` | data volume | `primaryStorageUuid`, `primaryStorageType`, `poolName`, `volumeProvisioningStrategy`, `volumeProtocol`, `diskOfferingUuid`, `diskSize`, `imageUuid`, `vmInstanceUuids`, `hostUuid`, `shareable`, `virtioSCSI`, `count` |
| `CreateImage` | image | `mediaType`, `imageFormat`, `platform`, `architecture`, `guestOsType`, `virtio`, `bootMode`, `baremetal2Image`, `backupStorageUuids`, `urlType` |
| `CreateHost` | hosts, by hand and by scan | `hypervisorType`, `clusterUuid`, `managementIps`, `sshPort`, `cpuSockets` (X-Dragon only), `iommuState`, `ept` |
| `CreateCluster` | cluster | `zoneUuid`, `hypervisorType`, `architecture`, `displayNetworkCidr`, `migrateNetworkCidr`, `cpuModel`, `checkCpuModel` |
| `CreateFlatNetwork` | flat network | `l2NetworkUuid`, `ipVersion`, `enableIPAM`, `networkCidr`, `startIp`, `endIp`, `netmask`, `prefixLen`, `gateway`, `addressMode`, `ipAllocateStrategy`, `dhcpService`, `dhcpIp`, `dns` |
| `CreateVpcNetwork` | VPC network | those of a flat network without `enableIPAM`; `vpcVRouterUuid`, `huaweiVRouterUuid`, `znsRouterUuid`, `enableSRIOV` |
| `CreateSecurityGroup` | security group | `templateId`, `vSwitchType`, `sdnControllerUuid`, `enableInnerCommunication`, `vmNicUuids` |
| `CreateVip` | VIP | `l3NetworkUuid`, `ipRangeUuid`, `requiredIp`, `qosType`, `sharedQosUuid` |
| `CreateEip` | EIP | with a new VIP `l3NetworkUuid`, `ipRangeUuid`, `requiredIp`; with an existing one `vipUuid` |
| `CreateLoadBalancer` | load balancer | `zoneUuid`, `loadBalancerType`, `frontendNetworkType`, `l3NetworkUuid`, `vipMethod`, `ipRangeUuid`, `ipRangeUuidV6`, `requiredIp`, `requiredIpV6`, `vipUuid`, `vipUuidV6`; for the type `SLB` also `backendNetworkUuid`, `slbOfferingUuid`, `enableHa`, `frontendNetworkEnableSRIOV`, `backendNetworkEnableSRIOV`, `primaryStorageUuidForRootVolume`, `poolName`, `volumeProvisioningStrategy`, `volumeProtocol` |
| `CreateListener` | listener of a load balancer | `loadBalancerUuid`, `serverGroupUuids`, `protocol`, `loadBalancerPort`, `instancePort`, `dataPlane`, `forwardMode`, `balancerAlgorithm`, `sessionPersistence`, `sessionPersistenceCookie`, `certificateUuid`, `securityPolicyType`, `aclUuids`, `healthCheckProtocol`, `healthCheckTarget`, `healthCheckMethod`, `healthCheckURI`, `healthCheckHttpCode`, `healthCheckInterval`, `healthyThreshold`, `unhealthyThreshold`, `maxConnection`, `connectionIdleTimeout`, `nbprocess`, `httpMode`, `httpVersion`, `httpRedirectHttps`, `redirectPort`, `statusCode`, `dataCompressed`, `dataCompressAlgorithm`, `tcpProxyEnabled`, `tcpProxyVersion` |
| `CreateInstanceOffering` | instance offering | `cpuNum`, `memorySize`, `reservedMemorySize`, `allocatorStrategy`, `maxNum`, `volumeTotalBandwidth`, `volumeReadBandwidth`, `volumeWriteBandwidth`, `volumeTotalIops`, `volumeReadIops`, `volumeWriteIops`, `networkOutboundBandwidth`, `networkInboundBandwidth` |
| `CreateDiskOffering` | disk offering | `diskSize` and the six `volume…` names of an instance offering |
| `CreateBackupJob` | backup job, in the step of the policy | `resourceType`, `attachedVolume`, `targetResourceUuids`, `backupStorageUuids`, `volumeWriteBandwidth`, `backupMethod`, `retentionType`, `retentionValue`, `retentionMonths`, `retentionYears`, `triggerNow`; with a remote storage also `remoteBackupStorageUuid`, `remoteRetentionType`, `remoteRetentionValue` |

A name is absent until there is a choice, and where the chosen type has no such setting. A list can be empty. The same
thing has the same name on every page, and a value is what the platform's API takes: a size is a number of bytes, a
bandwidth, a limit of IOPS and the retention of a backup job are texts. `targetResourceUuids` of a backup job are
volumes, for VMs their root volumes. No password and no other secret is among the values, nor a whole object. The last
report of an optional field counts until the next one, so report again when a value it depends on changes.

The tags go to the new resource and to nothing else that the page makes with it: for `CreateEip` to the EIP and not to
its new VIP, for `CreateLoadBalancer` to the load balancer and not to its VIP or its instances, for `CreateBackupJob` to
the scheduler job group (`SchedulerJobGroupVO`) and not to its jobs and triggers. Every host and every volume of one
form gets them. The tag's definition names the class of that resource, `L2NetworkVO` for an L2 network of any type and
`PrimaryStorageVO` for a primary storage of any type. The import of hosts from a file, the setup wizard, the pages of
vCenter, the editor of a resource stack and the form of a VPC router show no field.

On the new L2 creation page, declare `form.field` with resource `CreateL2Network`.
Treat zone, network type and switch type as optional while the user fills out the
form. A change to the zone, network type, switch type or selected clusters remounts
an optional field; a required one stays. Report tags for the current selection only.
Keep the native interface selection and validation intact. This slot does not apply
to the legacy creation page or the edit dialog.

For an additional option on the standard primary storage form, choose `form.field`. Its public
values omit connection details. To add an external provider, declare
`form.variant` with `resource` set to `CreatePrimaryStorage`. The title labels the option.
Neither slot runs in the initial setup wizard.

A provider form keeps draft connection details in its own component. Call
`onChange({identity, defaultOutputProtocol, url, config})` with four nonempty strings.
`config` contains a JSON object encoded as a string. When editing previously confirmed data,
call `onChange(undefined)` immediately and send the new value only after validation.
Do not put connection details into system tags. Use the shared `Textarea` for multiline
configuration. Set `showCount={false}` when the protocol has no character limit.

Cloud checks that the session can see the selected package and module before submitting.
The management node resolves the registered builder by identity and checks the expected
package owner when supplied. Existing clients can omit that optional field. Changing zones,
switching providers or removing a package must not submit stale values.

On the management node the storage is a bean of the interface `ExternalPrimaryStorageSvcBuilder` (reserved, as the
form), which it declares as its extension ("Start a plugin"):

```java
public class SampleStorage implements ExternalPrimaryStorageSvcBuilder {
    @Override
    public String getIdentity() {
        return "sample"; // what the form reports as identity
    }

    @Override
    public void discover(String url, String config, ReturnValueCompletion<AddonInfo> completion) {
        SampleController.of(url, config).describe(completion);
    }

    @Override
    public PrimaryStorageControllerSvc buildControllerSvc(ExternalPrimaryStorageVO storage) {
        return SampleController.of(storage.getUrl(), storage.getConfig());
    }

    @Override
    public PrimaryStorageNodeSvc buildNodeSvc(ExternalPrimaryStorageVO storage) {
        return new SampleNode(storage.getUrl(), storage.getConfig());
    }
}
```

`discover` looks at the storage when it is added; what it answers is stored with the storage, as JSON. The controller
creates, resizes and deletes volumes and snapshots, the node service prepares a host for them; one class can do both.
The storages in `plugin/zbs`, `plugin/xinfini` and `plugin/expon` of this repository show what the two interfaces ask
for. A storage that was added with the package belongs to it: the uninstall is refused while there is one, and an
update hands it to the builder of the new version, which must keep the identity.

An external storage package may register `ExternalPrimaryStorageVolumeTOExtensionPoint`
for its own primary storage. Use local data in `handles` and `convert` and return a platform
transport type. A queued command can outlive the package. For converted RBD volumes the
host must report exact disk identification support. The agent checks protocol, complete
path and volume UUID together. Test start, attach and detach on a compatible host and
rejection on an older host. Verify the original provider paths again after unloading.

The main VM list keeps its native view switch. Administrator toolbar plugins can call
`setFilterCondition({ key: "rootVolume.primaryStorageUuid", op: "eq", value: uuid })` to apply an
additional server-side condition and `setFilterCondition(null)` to clear their own selection.
The host list accepts `clusterUuid` instead. The optional `@zstack/design-biz-cloud/resource-filter`
component bundles the selector with the plugin. It reads paged resource names and UUIDs using the
current session. The plugin supplies its resource path, filter key and translated labels.

For a toolbar module declare the resource and local
module in `ui/slots.json`. For example, a package named `snapshot-csv-export` can declare this entry.

```json
[{"slot":"list.toolbar","resource":"Snapshot","module":"./ExportToolbar","title":"snapshot-csv-export.export"}]
```

Supply the title in both primary locales. The table passes its current `start`, `limit`, `conditions`,
`sortBy` and `sortDirection` in `query`. It omits the control if it cannot preserve a filter. No session
ID or rows are passed. Use the existing authorized list query and disable actions while `loading`.
Public networks also pass the native query type and scoped extra conditions for the account and cluster type.
Keep these fields unchanged when fetching each page. The host does not publish a toolbar for an unsupported scope.
For the current page keep the supplied offset and limit. For all pages start at zero, preserving every
condition and sort key. The package chooses its fields, validates completeness and formats the output.
Removing the package drops the control without changing the native toolbar.

The main Host list can also supply `filterCondition` and `setFilterCondition` to a toolbar.
The module may call `setFilterCondition({ key: "clusterUuid", op: "eq", value: uuid })` or
`setFilterCondition(null)`. A filter belongs to that module. The list ANDs it with the native
zone, URL, search and other modules' conditions. Clearing one filter leaves the others intact.
Changing the native scope or unloading the module discards its selection. Late calls from the
old scope are ignored. The list declares the allowed keys. The package supplies choices, labels
and selection logic. Check for the callback before enabling a control on earlier hosts.
Read-only exports continue to use `query` and `loading` as before.

**Conditions in the other lists.** `setFilterCondition` works in 632 lists. The keys of a list stand in
`filterKeys` of its name in the file `zstack-ui-server/ui-config/plugin-places.json` of the Cloud UI, or of the name it
gives in `keysOf`: fields of the rows as the management node calls them, such as `hostUuid`, `state` or `isolated`.
`value` is always a text, `"true"` or `"false"` where the field is one of the two. The key `__systemTag__` with a whole
tag, for example `metrics::watched`, keeps the rows that have it. A toolbar in a list without keys gets neither
`filterCondition` nor `setFilterCondition`. These are lists the page server does not fill with one plain query: roles,
virtual IDs and owners, bills, the performance and operation log lists, trash, IP ranges and IP statistics, services and
data sets of the AI products, sensors and disks of a host.

**A part of a text (contract 1.9).** `op: "like"` keeps the rows whose text contains `value`:

```tsx
setFilterCondition({ key: "installPath", op: "like", value: "ceph://pool-1/" });
```

`%` and `_` in `value` are plain characters. The keys are the text fields `list.filter` takes for the same list, own
ones and those of a related object such as `allVolumes.installPath` for VMs: the lines `1.8 list.filter` and
`1.9 list.filter` of `ui-exports.txt`. A field of a related object needs the same right as there; without it the call
does nothing.

**Lines for the confirm step.** A `form.field`, required or not, can hand `onChange` a second argument:
what the user entered, for the step in which the page shows everything before the submit.

```tsx
onChange({ valid: true, systemTags }, [
  { label: t("sample.domain"), value: domain },
  { label: t("sample.unit"), value: unit },
]);
```

Each line is a `label` and a `value`, plain texts in the language of the user. A page shows at most 20 lines of a part
and 200 characters of each text; a longer one ends with `…`. The lines belong to the call: a later one without them
shows none, nor does an answer that is not valid. Where a VM or a backup job is created or hosts are added by scan, the
lines stand at the end of the group of the step that has the field. A page without a confirm step, and the pages of an earlier contract, ignore them.
Never put a secret into a line.

A `detail.tab`, `detail.field` or `list.column` with a host refresh handler also gets
`refresh?: () => Promise<void>`. After a successful change, call `await props.refresh?.()` to request a refresh
of that detail or that table using the page's current query. A table can return as soon as it starts the refresh.
The callback accepts no query arguments and returns no page data. Most detail pages draw their content anew when they
load again, and a part on them starts from its first state; those of a VM, a host, a cluster, a primary storage and a
security group keep it. Handle a failed refresh separately from the completed change. A callback retained after unmount
or called while the slot displays another resource does nothing. Older hosts can omit it. The plugin still owns the
refresh of its own queries.

A `list.column` therefore also gets `refreshCount?: number`. It rises by one each time
its table starts a refresh: by the table's button, by `refresh()` or after a finished operation. The rows stay
mounted and the other props can stay the same, so repeat your own query when the number changes, one request for the
page, and keep showing the old value until the new one arrives. `FeaturePluginColumnCell` does all of this ("Columns of
a list"). A column the platform draws needs nothing: it repeats the query itself. Older hosts omit the number; there a
cell asks again only when its page changes.

A `list.toolbar` component can also call `await props.refresh?.()` after a successful action.
The host starts a refresh of the table that owns this toolbar with its current filters.
Other tables for the same resource keep their data. The request may still be in flight
when the promise resolves. Hosts without a refresh handler omit the callback.

**Columns of a list.** One entry `list.column` is one column of the list, drawn and exported as the
entry says:

```json
[
  {"slot": "list.column", "resource": "VmInstance", "module": "rate", "title": "metrics.rate", "export": true},
  {"slot": "list.column", "resource": "VmInstance", "module": "./Department", "title": "metrics.department",
   "column": "department", "export": true, "columnLayout": {"size": 200}}
]
```

- `module` without `./` is a column of the plugin's server part: the platform draws its text, the package needs
  `ui.slots` and `ui.i18n` but no page code. `module` `./Name` is a cell of the package's own.
- `column`, only beside a cell of one's own, names the column of the server part with the same content. `export`
  needs it.
- `export`: the column stands in the export dialog of the list, for the lists of the line `1.8 export` of
  `ui-exports.txt`. It is off without the key. The installation is refused with the name of the list where a list
  cannot do it.
- `columnLayout.size`: the width, 80 to 480.

The names are lower camel case. In an exported file `title` is the header of the column; the platform handles the
filters and pages of the list and the user's selection.

Provide a synchronous GET at `/<plugin-id>/export-columns`. The query parameters are `resource` (the list of the entry,
for example `Cluster.VmInstance`), `column`, and `resourceUuids` (up to 50 comma-separated UUIDs).
Return `values` as an object keyed by exactly these UUIDs. Each value is plain text. Use an empty string
when the resource has no related data. Validate the resource, field and identifiers in the plugin.
The page and the export call it in the session of the user. The column is the administrator's unless its entry names the
message of this GET in `requiredApis`; members of a project whose role allows the message then have the column too. The
platform does not check the UUIDs of this call: answer them only for resources the caller may read.
An unavailable provider, failed lookup, changed package or incomplete reply fails the export.
The built-in list and exports without the plugin field make no requests to that provider.

The handler of that GET, whose message extends `APISyncCallMessage` and has the three query parameters as fields:

```java
private void export(APIExportSampleColumnsMsg msg) {
    if (!"VmInstance".equals(msg.getResource()) || !"department".equals(msg.getColumn())) {
        bus.replyErrorByMessageType(msg, "no such column");
        return;
    }
    Map<String, String> values = new HashMap<>();
    for (String vmUuid : msg.getResourceUuids().split(",")) {
        values.put(vmUuid, departmentOf(vmUuid)); // "" when it has none
    }
    APIExportSampleColumnsReply reply = new APIExportSampleColumnsReply();
    reply.setValues(values);
    bus.reply(msg, reply);
}
```

**A cell that reads its value (toolkit 1.9.0).** A list draws a cell of the package's own once per row. A cell that asks
only for its own row asks 100 times on a page of 100 rows. `FeaturePluginColumnCell` asks for all rows of the page at
once and hands each cell its value:

```tsx
import {
  FeaturePluginColumnCell,
  type FeaturePluginCellProps,
  useFeaturePluginRead,
} from "@zstack/design-biz-cloud/feature-plugin-v1";

interface Certificates {
  certificates?: { uuid: string; daysLeft: number }[];
}

export default function DaysLeft(cell: FeaturePluginCellProps) {
  const read = useFeaturePluginRead();
  return (
    <FeaturePluginColumnCell
      {...cell}
      load={async (uuids) => {
        const { certificates } = await read<Certificates>({
          pluginId: "lb-certificate",
          method: "GET",
          path: "/lb-certificate/certificates",
          params: { uuids },
        });
        return Object.fromEntries(
          (certificates ?? []).map((one) => [one.uuid, one.daysLeft]),
        );
      }}
    >
      {(daysLeft) => daysLeft}
    </FeaturePluginColumnCell>
  );
}
```

- `load` gets the UUIDs of the rows, at most 50 in a call: 100 rows are two calls. It answers with one value per UUID. A
  row it leaves out shows `—`.
- It is called when the page shows a row it was not called for, at every refresh of the list, and with `pollInterval`
  so many milliseconds after each answer, always for all rows of the page. The same rows in another order call nothing,
  and nothing is called once the list is gone.
- The cells show `…` until the first answer, and later the old values until the new ones are there. After a failed
  refresh or poll all cells show 查询失败, with the reason as hover text, until the next good answer, as in a column the
  platform draws.
- Put one of it into a cell. A value can be an object with all that the cell shows. Each column asks for itself.
- In a `detail.field` the same cell asks for the object of the page.
- Request toolkit 1.9.0 as in "Public page toolkit v1". An older Cloud UI then refuses the package:
  `ui-shared: @zstack/design-biz-cloud/feature-plugin-v1 requires >=1.8.0 <2.0.0 >=1.9.0 <2.0.0, local Cloud UI provides 1.8.0`.

A `list.column` is appended after the list's own columns and is always shown. It is not in the user's column chooser,
and in an export of the list only with `"export": true`. A cell's module gets its own row and, where the
table above says so, the UUIDs of the page, not the other rows. A `detail.field` module may render its own buttons and
dialogs beside its value (there is no slot for a page action). A `form.field`'s resource is the operation the dialog
calls, so one plugin field serves every dialog of that operation that offers the slot (those in the table); an
operation started elsewhere carries no plugin option. In a resize `form.field`, `resourceUuids` are the uuids of the
volumes being resized, and `resources` the objects the dialog was opened on: the VMs in a VM's dialog, the volumes or
block volumes in the others; read `resourceUuids`. A `form.field` brings its own label: its `title` is not shown (it
heads a `list.column` and labels a `detail.field` or a `detail.tab`), the module renders the label with the field. The page
sets the field in line with its form: in the column of the inputs in the dialogs that resize a volume or clone a VM and
on the pages that create an L2 network, a volume, a cluster, a flat network, a VIP, an EIP, a load balancer, a listener
or an offering, in a card of its own on the other creation pages. So the module draws no label column of the platform's
width and no card, and its inputs get the width of the native ones;
a field that renders nothing takes no room. A resize dialog does not scroll: keep a field there to a few lines, one
higher than about 500 px pushes the dialog's buttons out of a small window. The field calls `onChange` with the system
tags it wants on the calls (a field that never reports adds none, and with no plugin field a resize dialog sends no
`systemTags`); the platform does not check system tags on the resize calls, the plugin checks its own (see "System tags
on existing operations"). A
field's tags are dropped when it leaves the page (its dialog closed, the wizard left, or the field replaced by its
error boundary), so a field reports when it appears and at every change, not only on a change; reporting the same tags
again is ignored, so a field may report at every render.

On `CreateVmInstance` the field gets empty `resourceUuids` and `resources` (the VM does not exist yet) and `values`,
which follow the wizard's form as the user changes it: `imageUuid` and `platform` of the image chosen (absent until
one is), and `count`, the number of VMs to create. The tags it reports are added after the platform's own
`systemTags` of the create call, once for the whole call: a count of three creates three VMs with the same tags.
The confirmation step does not show the tags, but the lines the field reports with them ("Lines for the confirm step").
The field's own input is not in the wizard's cached step data, so after
a reload of the page the field is rendered fresh and reports again, and a value the user typed into it (a
password) is gone. The same happens on a change between the standard and the quick tab: each tab has its own fields,
the create call carries only the tags of the tab it was sent from, and only that tab's fields hear the outcome. The
OVF import does not offer the slot, and a create from it carries no plugin tag. A create call's system tags are checked by the
platform against the loaded tag definitions (see "System tags on existing operations").
The packer and zstack-ctl refuse another slot kind or resource.

For `CreateVmInstance`, the optional `imageFormat` follows the selected image. The standard offering
supplies the selected `rootDiskOfferingUuid`. A custom offering supplies `rootDiskSize` in bytes.
Older hosts can omit all three. Read the current values on each render and avoid showing stale hints.
An informational field does not need to call `onChange` or change any request parameters.

A `form.field` module also gets `onSubmitted(listener)`. A field calls it to register one listener;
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
display is unchanged. Every form that has a field calls the listeners; a field that never registers gets nothing.

**Room on a small screen.** Look at each part in a window of 1366 x 640, which is what a browser has on a small
notebook, in both languages and with the longest names (Chinese names have up to 128 characters), several of them.

- A dialog of the platform is at most 80 % of the window high, and some do not scroll, for example the one that resizes
  the disks of several VMs. A field that lists something limits its height and scrolls inside it, otherwise the
  buttons of the dialog are out of reach.
- A tab of a detail page is 1062 px wide there. The columns of a `FeaturePluginTable` add up to 1040 px at most; more
  than that is cut on the right.
- A text without spaces, such as `80,443,8080-8090`, is one word, and a cell cuts it. Allow a break after each comma
  (`<wbr />`).

**What a host or a router answers.** Reasons that come from the agent, the router or the platform are English. A page of
the package shows them in the language of the user, at least those the user can do something about.

### Selecting native controls

Use a declaration when Cloud already knows how to perform the action, search or update.
The package chooses a binding and supplies the text. Cloud retains the query builder, validators,
permissions and dialogs.

For example, the `vm-description-search` package has this UI section in `plugin.yaml`.

```yaml
ui:
  slots: ui/slots.json
  i18n: ui/locale/
```

Its `ui/slots.json` contains one entry.

```json
[{"slot":"list.filter","resource":"VmInstance","module":"description","title":"vm-description-search.label"}]
```

Put `{"vm-description-search.label":"Description"}` in `ui/locale/en-US.json` and
`{"vm-description-search.label":"简介"}` in `ui/locale/zh-CN.json`. These three files form the entire
UI part. For native controls, `module` identifies an existing capability. The packer rejects remote
code, extra UI files, duplicate bindings and missing translations. Use the package ID as the title
prefix. The installer refuses a second package claiming the same slot, resource and module, unless both hide something.

| Slot on `VmInstance` | What the package selects | What Cloud checks |
| --- | --- | --- |
| `list.filter` | A searchable key such as `description` | The list permits only keys in its search allowlist. Selectors and vCenter retain their native choices. The existing table builds the query. `"requiredApis": []` gives the field to every user who has the column in the list; without it the field is the administrator's. |
| `globalConfig.field` | `<category>.<name>` of a setting: one of the platform such as `vm.uniqueVmName`, or one the package declares in its global config XML | The admin UI shows the setting with the control for its kind, see "Settings on the global settings page". Supply both the title and `<title>.description`. The platform updates the setting through its existing API. |
| `console.action` | An action registered in `guestActions`, such as `send.file` (a window of one's own: "Page slots") | The console checks the action grant and guest eligibility, then checks again on open. A VM without running QGA gets no file transfer button. |

The main VM list's `list.filter` allowlist names native columns and how each is
searched. A declared key adds that column to the search field menu; an undeclared column stays as it is. The
build and the installation refuse a key that the list does not have.

| Key | Column | Search |
| --- | --- | --- |
| `description` | 简介 | text |
| `defaultL3Network` | 默认网络 | text, matched against the network name |
| `lastHost` | 上次所在物理机 | text, matched against the host name |
| `cpuNum` | CPU | number range |
| `memorySize` | 内存 | number range, entered in GiB |
| `totalVolumeSize` | 云盘总容量 | number range in GiB, on the sum of the VM's volume sizes |
| `actuallySize` | 存储占用量 | number range in GiB, on the sum of the VM's volume actual sizes |
| `createDate` | 创建时间 | date and time range |
| `lastOpDate` | 最后操作时间 | date and time range |
| `defalutL3NetworkType` | 默认网络类型 | one of IPv4, IPv6 and 双栈; the key is spelled as in the native column |
| `zramSavedBytes` | 内存压缩节省合计 | number range in MiB, for the VMs that show a value in the column |

A range applies its lower bound as at least and its upper bound as at most; either may be left open.
The saved memory is a metric, not a field of the VM: the page server asks for it once for all VMs and passes the UUIDs
in the range on to the list query, which holds about 1,700 of them. A wider range on a larger cloud is refused with
an error, never answered with a part of the VMs.

**Search fields of the other lists.** 587 lists take a `list.filter`, the VM list with more keys than the
ones above. The line `1.8 list.filter` of `ui-exports.txt` has them as `<name>/<key>`, for example `Host/serverUuid` or
`Cluster.Host/ipmiAddress`: fields of the rows as the management node calls them. A text finds every row that contains
it, a number and a date take a range, sizes in GiB. A key that the list can search already adds nothing. Fields that are
true or false are not among them, nor are the tags of the rows, `__systemTag__` and `__userTag__`. For both use a
condition of a toolbar. With `"requiredApis": []` a key that is a column of the list is there for the users who may see
the column, any other key for every user of the list.

**Search fields of a related object (contract 1.9).** The rows of a list belong to other objects: a load balancer has a
virtual IP, a VM has an image. `<relation>.<field>` finds the rows by a field of such an object:

```json
{"slot":"list.filter","resource":"LoadBalancer","module":"vip.ip","title":"lb-search.address","requiredApis":[]}
```

The line `1.9 list.filter` of `ui-exports.txt` has them as `<name>/<relation>.<field>`. The field is one of the search in
the list of that object and takes the same values there, and it is there only for users who may open that list: an
account does not search its VMs by `host.name`. The title says whose field it is, 虚拟 IP 地址 and not 地址. A key goes
over one relation, `vip.l3Network.name` is refused. The list keeps earlier searches and sends all of them in one request,
so offer one or two related fields for a list: five or six at once can take the database more than a minute.

A package that also has remote modules may carry native entries of every kind in the same
`ui/slots.json`, for example `vm-primary-storage-filter` 1.2.0 with `list.filter` entries next to its
`list.toolbar` select. Each native entry passes the same checks as in a package without remote code, and each
title, with `<title>.description` for `globalConfig.field`, needs a text in both primary locales.

**Cards that count.** A `dashboard.card` with the module `count` shows how many resources there are,
without page code. The platform counts in the session of the user, with one request for all cards of the page.

```json
{"slot": "dashboard.card", "resource": "Tenant", "module": "count", "title": "metrics.networks",
 "count": {"lists": ["FlatNetwork", "VpcNetwork"],
           "conditions": [{"key": "state", "op": "!=", "value": "Destroyed"}],
           "groups": [{"title": "metrics.enabled", "conditions": [{"key": "state", "op": "=", "value": "Enabled"}]}]}}
```

- `lists`: one to three lists, whose numbers are added. The line `1.8 count` of `ui-exports.txt` has the lists that can
  be counted, those whose rows are one kind of resource. A user without the right to see a list gets no number of it,
  and no card when none is left.
- A card counts the kind of rows the list shows (`FlatNetwork` no public network, `Image` no image of the platform's
  own), in all zones and in every state, the recycle bin included. `VpcVrouter` also counts the routers of the HA
  groups, which have a page of their own.
- `conditions` limit the total further. `groups`, up to four, are further counts of the same rows, each with a title.
- A condition has the key of a field of the rows, an operator (`=`, `!=`, `>`, `>=`, `<`, `<=`, `like`, `not like`, `in`,
  `not in`, `is null`, `not null`) and, except for the last two, a value; `in` and `not in` take a list of up to 50,
  `like` finds the value anywhere in the field.
- `Tenant` counts what belongs to the signed-in account or project, `Dashboard` and `Monitor` what the user may read. A
  `MessageSource` has no owner, so its number on `Tenant` is 0. `Tenant` keeps the licence and the right the monitor
  screen has.
- A card whose number cannot be read is not shown, the other cards stay. That happens when a condition names a field
  that the rows of one of its lists do not have. The build does not check the field: look at the card once.
- The monitor screen draws the groups as parts of the total, with the rest as 其它. Groups that count a row twice are
  shown as numbers without a rest.
- Cards of several packages stand in the order of their ids, then of their files.

**Hiding native buttons.** Use the same file layout with an `action.hide` slot. `resource` is the name of a list or
detail page, `module` the key of one of its buttons:

```json
{"slot":"action.hide","resource":"PublicNetwork","module":"set.share.mode","title":"l3-sharing-visibility.setMode"}
```

A name stands for the toolbar and the menus of its list and for the menu in the header of its detail page. The same
objects listed inside another page have a name of their own: `L2Network.PublicNetwork` are the public networks of an L2
network, `PublicNetwork.Owner` those a public network is shared with. Declare one entry for each place. The line
`1.8 action.hide` of `ui-exports.txt` has every name and `<name>/<key>` for each of its buttons, the entries of a sub menu
among them; a sub menu goes when none of its entries is left. The build and the installation refuse a key that the place
does not have. The headers of the detail pages `AccountThirdPartyAuth` and `SmsGatewayServer` have no such menu.

The button goes for every signed-in user, and only from the page: native permission checks, the API behind the button,
grants and existing shares stay as they are, and so do other pages that start the same operation. Removing the package
restores the native buttons that the user could otherwise see. Install it only where this presentation is desired.

**Hiding a field, a column or a setting (contract 1.9).** The same layout takes three more kinds. `field.hide` takes a field
from a detail page, `column.hide` a column from a list, `setting.hide` a setting from 全局设置 or from the settings of one
resource. This entry takes the console address from the page of a VM, for users only:

```json
{"slot":"field.hide","resource":"VmInstance","module":"consoleAddress","title":"console-address.hidden","for":"users"}
```

`"for": "users"` leaves it to the administrators: `Admin`, `PlatformAdmin`, `IAM2SystemAdmin`, `IAM2SecurityAdmin`,
`IAM2AuditAdmin` and `OrganizationOperator`. Without `for` it goes for everybody.

**This is no protection.** Only the page leaves the thing out. The API still answers every user who has the right to ask,
and other pages that show the same value keep it. Use permissions for what a user must not learn or change.

- The lines `1.9 field.hide`, `1.9 column.hide` and `1.9 setting.hide` of `ui-exports.txt` have every name and
  `<name>/<key>`. A thing can have one key on the page and another one in the list: the architecture of a cluster is the
  field `cpuArchitecture` and the column `architecture`.
- A field goes from the page, from every card that has this key, not from a detail that opens in a dialog or a drawer.
  Leave a page at least one field: without any it shows a message instead of its cards, and the fields of packages have no
  place there.
- A column goes from the list, the choice of its columns, its export and its search. A list inside another page has a name
  of its own: `Cluster.Host` is not `Host`. With the column `name`, which no user can switch off, the link to the page of
  the object goes too.
- `GlobalConfig` is the page 全局设置 with its setting templates. `Cluster`, `PrimaryStorage`, `VmInstance` and `Volume` are
  the settings of one such resource. Settings that share a row go together, and a section goes with the last of its
  settings. The value of a hidden setting stays as it is and keeps its effect.
- Several packages may hide the same thing, buttons included. It is back at the next load of a page when the last of these
  packages is gone. A user who saved a choice of columns in the meantime has to switch the column on again.
- Not to be hidden: the memory optimization of a cluster and of a host; the settings of 高可用策略; the fields of the
  detail pages that take a `detail.tab` and are not in the line `1.9 field.hide`, such as `IAM2Project` and `Ticket`; the
  columns of the lists that are not in the line `1.9 column.hide`, such as `VpcNetwork.Auditing`; the columns by which a page
  of the platform opens a list with a filter, such as `state` of `VmInstance` and `status` of `CdpTask`; the fields
  `IPv4 CIDR` and `IPv6 CIDR` of a network.

Use the packages `vm-description-search` and `vm-name-setting` under `premium/feature-plugins` as
working examples. An unknown key grants no capability. To support a new action, first determine
whether it already exists in the host registry. If it does, use its key in the package. A new
underlying operation needs a supported implementation and permission check in the host or a
separate plugin API. Keep the decision to show the control in the package.

Test before install, after install, with a denied or unsupported target and after removal. For
`vm.uniqueVmName`, removal hides the switch and preserves the native setting's current value.
Use a fresh page or let Cloud refresh the plugin catalog before checking the result.

#### Settings on the global settings page

One `globalConfig.field` entry puts one setting on 全局设置 > 基本设置. The login `admin` and the platform
administrators who manage all zones see it there.

```json
[{"slot":"globalConfig.field","resource":"SecurityGroup","module":"sample.keepDays","title":"sample.keepDays"}]
```

`resource` is the name of a list page. The row stands under the heading of that page in the menu, here 资源中心 > 网络 >
安全组; the heading appears with the row if the page has none yet. `module` names a setting the package declares itself
(its category is the plugin's ID) or one of the platform. The definition on the management node decides how the row
looks, the entry has no field for it.

| Definition of the setting | Row and dialog |
| --- | --- |
| type `java.lang.Boolean` | switch |
| `validValues` in `@GlobalConfigValidation` | choice of these values |
| `inNumberRange`, `numberGreaterThan` or `numberLessThan` in `@GlobalConfigValidation` | whole number with a unit; the dialog refuses one outside the bounds, which are allowed values themselves, and a broken one such as 1.5 (up to m35 only the server refuses 1.5, after the dialog has closed) |
| `<secret>true</secret>` (reserved) | password input, which sets and changes the value but does not clear it; the row shows `******` or 未设置, never the value |
| anything else | text; it may be emptied when its default is empty |

A number without a bound is shown as text, so give every number one. Texts in the locale files beside the title and
`<title>.description`, each optional:

| Key | Text |
| --- | --- |
| `<title>.unit` | unit behind the number |
| `<title>.value.<value>` | label of one choice, otherwise the value itself |
| `<title>.empty` | what the row shows for an empty value, otherwise 未设置 |

A setting of the platform that holds a
secret (its name ends with `password`, `secret` or `token`) is refused, and a setting of another plugin gets no row: a
package depends on the contract, never on a second plugin. A setting that 全局设置 shows anyway, such as `vm.numa`, gets
no second row, and neither the build nor the installation says so: look at the page first. The row of a setting the
package declares is there while the plugin is loaded; a setting of the platform keeps its value when the package is
removed.

A value that a plugin gives a setting of the platform ("Another default for settings of the platform") is shown as the
value in effect, marked 由插件 {name} 设定, on 全局设置 and on the pages of 高可用策略. The pages do not send such a value
when the administrator left it as it was, so it stays the plugin's. The platform's default, chosen while the plugin's
is in effect, is refused by the management node with a sentence that names the plugin; 恢复全局设置 brings back the
plugin's value of every setting. Other pages that read a setting themselves show what is stored, the platform's default.

An account or project member gets no setting of a plugin, except the default order of a list and what is set for a single
resource that they own or that is shared with them.

#### The order in which a list opens

A setting of the package's own with the name `list.defaultOrder.<list>` says in which order this list opens. Its value
is `<column>.asc` or `<column>.desc`. The example is `premium/feature-plugins/vm-list-order`.

```xml
<config>
    <category>sample</category>
    <name>list.defaultOrder.Host</name>
    <description>The order in which the list of hosts opens.</description>
    <type>java.lang.String</type>
    <defaultValue>managementIp.asc</defaultValue>
    <validatorRegularExpression>^(name|managementIp)[.](asc|desc)$</validatorRegularExpression>
</config>
```

- **Which lists.** Those with a page of their own. The line `1.8 list.defaultOrder` of `ui-exports.txt` has their names
  and, as `<name>/<column>`, the columns: the ones a user can sort the list by. The build and the installation refuse a
  default value with another list or column. An earlier contract has only `VmInstance`, with `name`, `defaultIpv4`,
  `cpuNum` and `memorySize`. The package needs a UI part; its locale files alone are enough.
- **When it applies.** When the list opens, for the administrator, accounts and project members. An order the user has
  chosen stays while the list is open, and when the user comes back to it with the browser's Back. Opened again by the
  menu or loaded again, the list has the plugin's order, as it has the platform's without a plugin. The lists among the
  details of an object, in a dialog, a drawer or a selection keep the platform's order, and so do the VMs of vCenter.
- **When it does not.** Without the package, also when its setting is still stored, with a list or a value the page does
  not know, and when the page cannot read the orders or has no answer for ten seconds. The list then opens as the
  platform has it. So do the lists `RemoteBackupStorage` and `ScsiLun`, always: the questions of these two pages carry
  no order, a click on the head of the column changes nothing there either. One package sets the order of a list: the
  installation of a second one is refused.
- **When it changes.** The pages read the orders after a login, after a change of the project, when a package comes or
  goes and when the administrator saves a setting on 全局设置. A changed order reaches other open sessions at their next
  login or reload.

Let the administrator change it by a `globalConfig.field` entry with the name of the list as `resource` and
`<id>.list.defaultOrder.<list>` as `module`; the values are a choice with `validValues`, otherwise a text. A list that
the line `1.8 globalConfig.field` does not have, such as `Image.Recycled`, takes the name of its page, `Image`.

In the list of VMs, rows that are equal in one of these four columns then follow by their UUID, so that no VM is on two
pages. The order by name uses UTF-8 bytes: digits come before English letters and these before Han characters, digits
inside a name are compared as text. The IP is the IPv4 address on the default network, compared as a number. In every
other list the order is the one a click on the head of the column gives.

### Plugin pages call the management node

A plugin page calls the management node's REST API with `useFeaturePluginQuery` (GET) and `useFeaturePluginAction`
(POST, PUT, DELETE, shown in the operation history) of `@zstack/design-biz-cloud/feature-plugin-v1`, on the session of
the user. Each call names a plugin id, which must be that of a loaded plugin, and the path is checked against that id:
a page reads any GET path. Only `/global-configurations`, `/zql`, `/batch-queries` and `/vm/sched-history`, with
everything below them, stay with administrators: the management node answers them for every account and the platform's
own pages narrow them down for a tenant, so the page server refuses them to one ("feature plugin <id> can read <path>
only for an administrator"). By default a page writes only the APIs under `/<id>/` and the
per-resource settings of category `<id>`, in exactly two forms: `PUT
/resource-configurations/<id>/<name>/<resourceUuid>/actions` (body `{updateResourceConfig: {value}}`) and `DELETE
/resource-configurations/<id>/<name>/<resourceUuid>` (back to the default). Except for the declared platform actions
and resource settings below, other writes are refused by the BFF ("feature plugin <id> can only change APIs under
/<id>/"). A path is plain segments of letters, digits and `._~-`. The check
keeps a page to its own paths by the id it passes; it is not a sandbox: the management node checks the session's
permissions as for any call, and refuses these two writes unless the session is the admin's (see "Per-resource
settings"). Packaging against a target WAR and installing a feature plugin reject an id matching a platform category
in classes/globalConfig XML, even if the plugin declares no settings. This does not audit already installed plugins at
reconciliation or categories present only in the database.

**Monitoring reads.** A page uses the same session and platform permission checks for
`GET /zwatch/metrics` and `GET /zwatch/events`. Bound both the time range and the number of samples.
For a load balancer, query `LoadBalancerBackendSessionNumber` for a listener and its back-end NIC addresses.
Use the latest sample per `ListenerUuid` and `NicIpAddress`, matching the address to the selected listener's
back ends. A missing point does not establish zero sessions. An address alone cannot identify a VM across
networks. Keep ambiguous matches separate.

The management node contract admits `org.zstack.zwatch.datatype.Datapoint` returned by
`GetMetricDataReply.getDatas()`. Read each point's `getTime()`, `getValue()` and `getLabels()`.
The internal `GetMetricDataMsg` reads as the system administrator. Never use it to answer a tenant request.
A tenant-facing feature must query the scoped API using the caller's session. Rule engine internals remain
outside the contract.

Use `python3 build/feature-plugin/zpkg_tool.py gen-metric-catalog --platform-lib <war>/WEB-INF/lib --out FILE`
to list the release's declared metrics and labels, and `--baseline FILE` with the list of an earlier release
to compare the two. Removal or renaming fails the check. Adding a metric or a label is allowed. The catalog
does not guarantee a live sample.
For an example, see `premium/feature-plugins/lb-backend-sessions` and its Cloud UI project. The page
queries five minutes of data at 30-second intervals using the current administrator session.

**KVM host gauge snapshots.** See `premium/feature-plugins/numa-advisor`. Use
`sdk.register_metric_collector` for gauges named `zstack_feature_plugin_<id>__<suffix>` (replace
hyphens in the plugin id with underscores). The agent drops a collector's whole answer, with a log line that
names the plugin and the metric, if a name is not of this form or occurs twice, if it holds a summary or
histogram, or if the exporter or Prometheus cannot read it. The next good answer is exported again.
A collector exports at most 10,000 metric lines (samples) at one scrape, in the order it gives them. The rest is left
out, and the agent's log says `feature plugin <id>: <n> metric lines beyond the limit of 10000 are not exported`.
Export sums or the largest few instead of one line for each connection, process or address.
Declare one `org.zstack.zwatch.prometheus.HostMetricSubscription`
Spring singleton with a list of 1–32 suffixes. Use lowercase letters, digits and single underscores,
beginning with a letter. All gauges must have the same labels. Put a sample timestamp gauge first.
The management node queries the existing KVM exporter scrapes every 30 seconds while loaded, matching
each gauge to the first gauge's scrape time. No raw expression or tenant endpoint is exposed.
`snapshot()` returns the most recent result by host UUID and suffix. Treat points as read-only.
Discard missing, ambiguous or stale data. Check the timestamp gauge's value in seconds, since
`Datapoint.getTime()` is the query time. Failure, a partial multi-node reply and unload clear the snapshot.
A snapshot can be older than the host's own answer by the platform's scrape interval (20 seconds) and these 30 seconds
together. After an operation on a host take the timestamp gauge to tell what was measured before its end from what came
after it, or ask the agent part.
Without usable observations, the example leaves the platform's host order unchanged. Online logical CPUs
are a topology hint only. The plugin does not bind vCPUs, reserve memory or change running VMs.

The agent part measures. The exporter calls `collect` at each scrape:

```python
GAUGE = 'zstack_feature_plugin_sample__'


def collect():
    sampled = GaugeMetricFamily(GAUGE + 'sample_time', 'Time of the sample in seconds')
    sampled.add_metric([], int(time.time()))
    latency = GaugeMetricFamily(GAUGE + 'latency_ms', 'Latency to the gateway in milliseconds')
    latency.add_metric([], measure())
    return [sampled, latency]

sdk.register_metric_collector('sample', collect)  # in start()
```

`GaugeMetricFamily` comes from `prometheus_client.core`. The management node part reads the last value from the bean
`subscription`, a `HostMetricSubscription`:

```java
/** The latency of a host in milliseconds, null when there is no fresh sample. */
public Double latencyOf(String hostUuid) {
    Map<String, List<Datapoint>> gauges = subscription.snapshot().getOrDefault(hostUuid, Collections.emptyMap());
    List<Datapoint> time = gauges.get("sample_time");
    List<Datapoint> latency = gauges.get("latency_ms");
    if (time == null || time.size() != 1 || latency == null || latency.size() != 1
            || System.currentTimeMillis() / 1000 - time.get(0).getValue() > 90) {
        return null;
    }
    return latency.get(0).getValue();
}
```

**Publishing gauges in ZWatch.** A snapshot stays private by default.
To make a subscribed gauge available in the administrator's host metric list, charts and threshold
rules, pass a second argument mapping its suffix to a platform unit. The following declaration belongs to `gauge-probe`.

```xml
<bean id="subscription" class="org.zstack.zwatch.prometheus.HostMetricSubscription">
    <constructor-arg><list><value>sample_time</value><value>latency_ms</value></list></constructor-arg>
    <constructor-arg><map><entry key="latency_ms" value="TimeDuration"/></map></constructor-arg>
</bean>
```

Charts and alarms tell the hosts apart by the label `HostUuid`. A third argument lists at most 8 further
labels of the exporter that the published gauges keep, for example `disk`: queries, charts and alarm rules choose by
them. Every gauge of a subscription carries them, the timestamp too.
The chart and alarm use namespace `ZStack/Host` and metric
`zstack_feature_plugin_gauge_probe__latency_ms`. Supported units are `TimeDuration` (milliseconds),
`Bytes`, `Count` and `Percent`. The timestamp in this example stays private.

The pages show a gauge only when the package names it in both languages, with the line
`ZStack/Host/zstack_feature_plugin_gauge_probe__latency_ms: <name>` in `classes/zwatch/<id>.zwatch_i18n_cn` and
`classes/zwatch/<id>.zwatch_i18n_en`. A gauge without a name is there for the API alone. The monitoring page of a host,
and that of a VM in its external monitoring, ends with a chart for each named gauge under the name of the plugin. A
gauge with one further label has a line for each value the user chooses. One with two or more further labels gets no
chart, because a chart tells its lines apart by one label.

Gauges of VMs (reserved) take a subscription of their own, next to the one for hosts; a package has at most one
of each.

```xml
<bean id="vmSubscription" class="org.zstack.zwatch.prometheus.HostMetricSubscription">
    <constructor-arg value="VM"/>
    <constructor-arg><list><value>vm_sample_time</value><value>steal_percent</value></list></constructor-arg>
    <constructor-arg><map><entry key="steal_percent" value="Percent"/></map></constructor-arg>
    <constructor-arg><list/></constructor-arg>
</bean>
```

The collector names the VM in the label `vmUuid`. ZWatch and the points of `snapshot()` name it `VMUuid`; the snapshot
stays keyed by host. The gauges stand in the namespace `ZStack/VM`. Whoever sees a VM reads its gauges and sets alarms
on them. Gauges of hosts stay with administrators, and only administrators send gauges of either kind to an HTTP
receiver, which gets them for all accounts. While a host still reports a VM that has moved away or is gone, that series
is left out everywhere; what it reported before the VM moved stays in the VM's history.

Queries read existing KVM exporter scrapes directly and require no recording rule reload. No plugin
expression is accepted. After unloading, the gauge disappears from the catalog and its existing
alarms report no data. Reinstalling with the same name reconnects those alarms. Keep the unit stable.

**Plugin log categories.** The management node loads the category with the package. See
`premium/feature-plugins/audit-log`. Its Spring XML declares a singleton `LogCategoryDriver` with key
`audit` and localized labels. The platform prefixes the key with the plugin id. A duplicate key within a
package fails activation. `GET /log/plugin-categories` lists the active keys and labels on the answering
node for administrators. It exposes no destination configuration.

Inject the same singleton and the parent bean `PluginLogCategories` as a `LogCategoryDriver.Publisher`.
Call `publisher.publish(category, fields)` with up to 32 string fields. The platform encodes one JSON
record of at most 1536 UTF-8 bytes. Only the current instance can write, and only after a destination is
configured. A true result indicates local acceptance. It gives no delivery guarantee. A queued audit
notification may be dropped under load or during unload. Do not send credentials, session identifiers,
request bodies or error dumps. The example forwards a subset of the committed audit metadata.
The acting account does not determine project ownership. Project routing is unsupported.

The existing admin-only external service configuration for `FluentBitServer` stores a separate subscription
with only a `pluginLog` object. For example, its JSON payload can be

```json
{"pluginLog":{"name":"Operations","category":"plugin.audit-log.audit","host":"192.0.2.10","port":"514","mode":"tcp","facility":"LOCAL0"}}
```

This uses a distinct file and exact Fluent Bit tag for the category. Legacy server rows, account routes and
the tenant quota stay unchanged. An older management node ignores the subscription because it contains
no native input or output sections. Unloading withdraws the category and stops new records. Existing
buffers may still drain. The subscription remains available for the same plugin id and category on reinstall.

**The platform's own logs.** A package may read, and only read, two logs of its node: `logs/management-server.log` of the
management node's Tomcat (the system property `catalina.home`) and `zstack-ui/logs/zstack-ui-server.log` in the home
folder of the user zstack. The platform moves a full log away and starts a new file of the same name. The form of the
lines may change with any version.

**Updating an existing resource setting.** Declare the exact category and name on
the slot or route in the package. The VM detail field in `vm-boot-delay` uses this entry in `slots.json`.

```json
{"slot":"detail.field","resource":"VmInstance","module":"./VmField","title":"vm-boot-delay.title",
 "resourceConfigs":[{"category":"vm","name":"bootMenuSplashTimeout"}]}
```

Use `useFeaturePluginQuery` to read `/resource-configurations/{resourceUuid}/vm/bootMenuSplashTimeout`.
When the user saves, call `useFeaturePluginAction` with the slot's current resource UUID and a string
value. The following code runs inside the plugin.

```ts
await run({
  pluginId: "vm-boot-delay",
  method: "PUT",
  path: `/resource-configurations/vm/bootMenuSplashTimeout/${resourceUuid}/actions`,
  name: t("title"),
  body: { updateResourceConfig: {
    category: "vm", name: "bootMenuSplashTimeout", resourceUuid, value: draft
  } }
});
```

The BFF checks the declaration, method and matching fields in the path and body. A declaration grants
no additional management-node permissions.
After success, refresh the field's query and
call the optional page `refresh` callback. A refresh failure must never replay the write.

This example accepts 1–65534 milliseconds. KVM reads the setting on the next VM start with the boot
menu enabled. Saving the setting leaves the running domain unchanged. Removing the package removes
its editor and keeps the native per-VM setting.

**Deleting the value again (contract 1.9).** The same declaration lets the page delete the value a resource has of its own.
The setting then follows what applies without it, that of the cluster or the global one:

```ts
await run({
  pluginId: "vm-boot-delay",
  method: "DELETE",
  path: `/resource-configurations/vm/bootMenuSplashTimeout/${resourceUuid}`,
  name: t("followDefault"),
});
```

The call has no body and is for one resource. For several, call it for each of them, as for writing. The platform deletes
the value in the session of the user, who needs the right to `APIDeleteResourceConfigMsg`. A role gives it apart from the
right to change the setting. The answer is empty, also when the resource had no value of its own: read the setting again to
show what applies now. A global setting has no such call: the platform can only reset all of them at once, and on 全局设置
the user enters the default.

**Calling operations of the platform.** A page can run operations the platform has: any API with a REST
route that is answered by an event. Name their classes in `platformActions` of the entry in `ui/slots.json` or
`ui/routes.json` whose page part calls them.

```json
[{
  "slot": "list.toolbar",
  "resource": "Cluster.L2Network",
  "module": "./AttachButton",
  "title": "cluster-batch-l2.field",
  "platformActions": ["org.zstack.header.network.l2.APIAttachL2NetworkToClusterMsg"]
}]
```

Call them with `useFeaturePluginAction`: the plugin id, method and path of the platform's own REST API and its body.

```ts
await run({
  pluginId: "cluster-batch-l2",
  method: "POST",
  path: `/l2-networks/${l2Uuid}/clusters/${clusterUuid}`,
  body: {},
  name: t("attach"),
  resourceName: network.name,
});
```

The operation log shows `name` as the operation and `resourceName` as 操作资源. Name every resource the call is about,
such as all the VMs of a batch: the audit of the platform knows them only one by one. The log keeps the first 1024
characters. A platform up to contract 1.11 may have no entry for a call with a longer text, so shorten it in the package.

The operation runs in the session of the user, with the platform's rights, checks, quota and audit; the operation
record is that of the plugin call. The declaration grants no right, it only says what the package's pages may ask for:
the page server sends the call with the header `X-Plugin-Platform-Apis` and the declared classes, and the management
node refuses any other API. Without a declaration the page server refuses the call.

An operation may also run as a long job, with `POST /longjobs` and the simple name of the declared class as `jobName`. The
operation record follows that job to its end. The packer and `zstack-ctl` refuse `APISubmitLongJobMsg` and
`APIRerunLongJobMsg` (name the operation itself), what changes, resets or removes a setting, global or of one resource
(use `globalConfig.field` and `resourceConfigs`), and the APIs of plugins, login and session.

An administrator sees the declared operations before the installation. `zstack-ctl plugin check` and `zstack-ctl plugin
install` print their class names. The page 插件和模块 shows them under 使用的平台操作 in the list of packages and in the
confirmation of an installation or an upgrade, with the names the audit page has for them.

A call marked as a read carries the request header `X-Read-Only: true`. The management node then runs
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

A call to an operation of the platform carries the request header `X-Plugin-Platform-Apis` with the full
class names of the operations the package declares, separated by commas. The management node runs the call only if its
API is one of them. It refuses any other with HTTP 400 and the error `ORG_ZSTACK_REST_10001` ("the feature plugin does
not declare the operation <name> of the platform", in the caller's language) before the session check, the message, the
job and any record. For a long job the operation counts, not the API that submits it: the `jobName` of the call has to
be the simple name of a declared class. A package that declares `org.zstack.header.image.APIAddImageMsg` may therefore
add an image directly or as a long job. The header can only forbid: permissions, parameters, quota and records are those
of the platform in the user's session, and a call without the header is handled as before.

`useFeaturePluginRead()` returns a function `read(request)` that reads without leaving an operation
record or a toast, never answered from a cache. `read({pluginId, method: "GET", path, params?})` reads any REST
path of the management node, as `useFeaturePluginQuery` does, with `params` as the query string.
`read({pluginId, method: "PUT" | "POST", path, body?})` calls the plugin's own read API (an `APISyncCallMessage`,
path under `/<pluginId>/`) with a body; the management node refuses an API that is not synchronous before it runs
(`X-Read-Only: true`; a GET carries no such header). Either form resolves with the API's answer and rejects with
a `FeaturePluginApiError` (below). A body with GET, or params with PUT or POST, is a type error; another method is
refused. Unlike
`useFeaturePluginQuery`, the function may be called after the component that took it has left the page.

A read (`useFeaturePluginRead`, `useFeaturePluginQuery`) or a call (`useFeaturePluginAction`) that fails rejects with
`FeaturePluginApiError` (`@zstack/design-biz-cloud/feature-plugin-v1`): `message`, the text for showing, in the
caller's language; `code`, the management node's global error code (else the error's code); `args`, the text's
arguments; `causes`, for a list refusal, each with its `code`, `message` and `args`, one level deep. A refusal of the
channel itself carries the page server's own code (such as `INTERNAL_SERVER_ERROR`) and no causes; a network failure,
or a call's operation that failed without a management node's error, carries no `code`. Without an answer of the platform
(no connection, 502 to 504 from nginx, or a management node that is away, with a code such as `ECONNREFUSED`)
`message` is the text that the platform's own pages show then; only `downloadFeaturePluginXlsx` hands on the browser's
words. A page decides by `code`, `causes[].code` and `args`, and treats a failure without a code as an unknown one,
never by the text, which changes with the console's language.

`SYS.1006` is the management node's code for a missing right and for every `Platform.operr`. A GET below `/<pluginId>/`
that is refused with it fails with the plugin's reason, as above. A GET of the platform reads `{"inventories": []}` then,
as on the platform's own pages.

#### Sending a file as an image

`useFeaturePluginImageUpload()` returns a function that sends a file to an image storage as a new image: a file the user
chose, or one the page makes itself, such as several files packed as a CD image. It is the upload of the image page:
rights and quota of the user, the task in the task list with its progress and with 暂停 and 取消, and then an image like
any other. The entry that uses it declares both operations; without one of them nothing is started.

```json
"platformActions": ["org.zstack.header.image.APIAddImageMsg", "org.zstack.header.longjob.APICancelLongJobMsg"]
```

```tsx
const upload = useFeaturePluginImageUpload();

const { done, cancel } = upload(
  { pluginId: "my-plugin", blob: file, name: file.name, format: "iso", mediaType: "ISO", backupStorageUuid,
    architecture, platform: "Linux", systemTags: [`my-plugin::disc::${vmUuid}`] },
  ({ phase, sent, total }) => setProgress({ phase, sent, total }),
);
const { imageUuid } = await done;
```

`phase` is `adding`, `uploading`, `paused` (the connection broke, or somebody paused the task) or `confirming` (all is
sent, the storage still works on it). After a broken connection the function goes on by itself. `done` rejects with an
error named `AbortError` when the task was cancelled, by `cancel()` or in the task list, otherwise with a
`FeaturePluginApiError`. What an author has to know:

- **`done` means that the image is ready and as large as the file. For `qcow2` it means only that it is ready:** the
  platform shows the size of the disk inside such a file, which says nothing about the size of the file.
- **An upload cannot be continued after a reload of the page.** The browser gives the file to that page only. The upload
  goes on when the user opens another page of the console in the same tab, and ends when the tab is reloaded or closed.
  About 30 seconds later the platform pauses the task, and the unfinished image stays until the task is cancelled. Let
  the browser ask before the page is left (`beforeunload`), and let the package clean up: with a tag of its own on the
  image the page finds the task again (`operationLongjobList`), and a server part can cancel it (`CancelLongJobMsg`).
- **`cancel()` may take up to a minute.** Shortly after a broken connection the storage still waits for the rest, and a
  cancel at that moment could leave data behind, so the function waits first. **It may also find the image ready.** Then
  `done` has the `imageUuid`, and the page deletes the image itself (declare `org.zstack.header.image.APIDeleteImageMsg`).

### Require an add-on for a package

*Reserved, see [Contents](#contents).*

If the package itself requires a licensed module, put its exact module identifier in `plugin.yaml`
before signing. Replace `<module-id>` with the identifier used by the license service.

```yaml
license:
  addon: <module-id>
```

Omit the field for a package without this requirement. A blank name fails validation. The check
also applies to existing packages that declare an add-on. It grants no API permissions or quota.

The management node checks the add-on before starting a plugin. Its regular license refresh
rechecks the same package digest. On loss of authorization the plugin becomes `Unlicensed`,
stops accepting new work and loses approval for its UI and agent parts. In-flight work may still
be finishing. The installation record and data stay in place. When the license returns, the node
can load that version again and verifies its roles before publishing it. Use the normal install
or upgrade operation for a different version.

Code that uses a separately licensed platform capability must still check it when invoked.

### Licensed platform capabilities

Some platform capabilities need an enterprise license, and the platform checks that in its API layer only: a plugin
reaching the capability through the platform's internal messages is not checked. The one known case: running a
command or script in a guest, or uploading a file to it, through the guest tools service (the APIs check the
license; the internal guest command message does not). A plugin that uses such a capability asks first and does not
use it when the answer is no: `org.zstack.header.plugin.sdk.PlatformLicenseQuery.isEnterprise()`
answers whether the platform's license is an enterprise license at that moment; the answer can change while the
platform runs, so ask each time. `isAuthorized(module)` answers the same way whether the license
authorizes one licensed module, named as in `license.addon` ("Require an add-on for a package"); a trial license
authorizes every module here, while a package with that `license.addon` needs the module itself. Nothing else of the
license is given to a plugin (`LicenseManager` is not in the
contract). A plugin gets it by autowiring the interface (`@Autowired PlatformLicenseQuery`): the platform's license
module provides the bean `PlatformLicenseQuery`. A platform without that module has none, and a plugin autowiring it
then fails to load unless it declares the field optional (`@Autowired(required = false)`).

```java
if (!license.isAuthorized("<module-id>")) {
    throw new OperationFailureException(Platform.operr("ORG_ZSTACK_PLUGIN_SAMPLE_10002", "the license lacks the module"));
}
```

## Uninstall, upgrade and the plugin's data

- Uninstalling a plugin deletes its data: the tables its schema files (`db/*.sql`) create, its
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
- The uninstall of a plugin checks "in use" (`lifecycle.inUseQueries`) twice: before it asks for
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
- A plugin's `lifecycle.cleanup` statements run in one place only: the data removal (`remove-data`,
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
  out of the backup), a `RESTRICT` or `NO ACTION` key (the statement fails and the removal stops before the plugin's
  tables are dropped, naming the backup and the database's reason with the table that refers: delete the referring
  rows, then run the same command again), triggers, a non-deterministic condition (`NOW()` and the like, `RAND()`,
  `UUID()`, a user variable), and rows a condition matches that are inserted between the backup and the delete. A
  statement on a table the platform no longer has is left out, one on a column it no longer has deletes nothing and is
  only warned of; the removal goes on. A package stored before this
  rule whose statements are of another form is refused at its
  removal: upgrade the plugin to a package in the form and uninstall it then, or, while it is installed, to keep
  its data, stop every management node, run `zstack-ctl plugin uninstall <id> --rollback`, then start them.
- When the package of an installed plugin is missing from the plugin repository, its tables and config
  values cannot be identified and are kept. If the plugin declares `lifecycle.cleanup` statements (in the installed
  package or the one a node laid out), the uninstall is refused, nothing removed (`plugin <id> is not uninstalled: its
  package <version> sha256 <sha256> is not in the plugin repository, and the package is needed to know what the
  plugin created (the rows its lifecycle.cleanup statements name) and to back it up before it is removed; nothing is
  removed. Add that package to the plugin repository again, then uninstall the plugin again, or, to keep its data,
  stop every management node, run zstack-ctl plugin uninstall <id> --rollback, then start them (zsha2 stop-node
  and zsha2 start-node on a zsha2 pair)`); with the package back the uninstall backs up and removes as usual.
  Without cleanup statements the uninstall goes on, deleting nothing, and checks "in use" again after the
  confirmation. `zstack-ctl plugin uninstall <id> --rollback` (the management node's undo of an install that failed
  to load, and the recovery by hand) keeps all of a plugin's data, its rows in platform tables included:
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
  with an error saying so; uninstalling the plugin again through the platform's API (`UninstallFeaturePlugin`; it
  needs no install) unloads it on every running node and removes the data. The License page lists installed plugins
  only: there the way is to install the same package again and to uninstall it. Both ways also finish a removal that
  failed or stopped half way.
- Before the removal, the management node asks every running node, itself included, for its plugin list and what it
  has loaded: if a node still lists the plugin, still has it loaded, or does not answer, nothing is removed and the
  uninstall answers the same error, naming that node. An uninstall again whose first part ran elsewhere (by hand
  on another node) brings the answering node's own records to the desired state first, so that it unloads the
  plugin too.
- Typed by hand (without `--json`), `zstack-ctl plugin remove-data <id>` and `zstack-ctl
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
- The uninstall records which package's data is still to be removed: the plugin's id, version and package checksum in
  the table `FeaturePluginRemovalVO`, written as the plugin leaves the desired state with its data to go (not by
  `--rollback`). An uninstall again, or `zstack-ctl plugin remove-data <id>` by hand, removes the data of exactly that
  package, also when the repository holds several versions with the same schema files, and also for a plugin without
  schema files (its config values, timeouts and cleanup statements go; an uninstall again through the API also unloads
  it from nodes that still run its code). The record goes with the removal, as its last step, and when the plugin is
  installed again. If the recorded package is no longer in the repository, the rerun is refused naming the plugin, the
  version and the checksum, and nothing is removed: add that package to the repository again (`zstack-ctl plugin
  add`), then uninstall again. zstack-ctl says whether the package of a rerun came from the record or was matched by
  content. `remove-data` by hand with `--sha256` naming another package than the recorded one is refused and removes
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
  deletes, after a backup, the tables and values an uninstall by an older platform left, when the package that
  created them is in the repository.
- A rerun, with a record or by content, is refused, naming the package, while another installed plugin's package
  is missing (below). By hand: `zstack-ctl plugin uninstall <id>` backs up, takes the plugin out, records the
  package and prints the ways to remove the data: an uninstall through the platform's API (the call above; the
  License page lists installed plugins only), which unloads the plugin on every node and then removes the data,
  or stopping every management node, running `zstack-ctl plugin remove-data <id> --sha256 <sha256>`, then
  starting them (`zsha2 stop-node` and `zsha2 start-node` on a zsha2 pair). The running management nodes unload the
  plugin within a minute; while another management node runs, that remove-data is refused (above), also after a
  restart; on a single management node it runs once that node has unloaded the plugin.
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
- After a dump of an older platform version was restored, run `zstack-ctl upgrade_db` before the start; the start says
  so.
- An upgrade keeps tables, schema history and values. A reinstall after an uninstall is a first install: its
  migrations run from the first file.
- A schema file may create only the plugin's own tables. Install and upgrade read the schema files exactly
  (comments and string literals are not SQL) and refuse a package whose files cannot be read so (an unterminated
  string or comment, an escaped backtick in a name, an executable comment `/*! */`, a table outside the `zstack`
  database, a name that is not a table name, a statement renaming a table), or that create a table of the platform
  (the `CREATE TABLE` and `CREATE VIEW` names of the platform's own schema files in the war, `FeaturePluginVO`,
  `schema_version`) or of another installed plugin, or a table that exists and is not left by an earlier install
  of the same plugin (its schema history marks those). A schema file may change only tables the package itself
  creates: the packer and the install refuse a statement that changes any other table or its rows.
  Reading a platform table is allowed. Write each `UPDATE` and `DELETE` on one table without an alias; an `UPDATE` reads
  a platform table in a subquery in brackets, not in a join. `CALL ADD_COLUMN`, `CREATE_INDEX` and the platform's other
  procedures that get the table first are judged by that table. A call of any other procedure the package does not
  create is refused, `RENAME_TABLE` too: an uninstall could not follow the new name.
- The records of a plugin's own tables (`mn.entities`) stand apart from the platform's. One statement (`SQL.New`,
  `Q.New` of several entities, `createQuery`) names records of the plugin or of the platform, never both, not in a
  subquery either: the platform refuses it when it runs, and a unit test that replaces the query does not see it. Read
  one side first and give its UUIDs to the second statement, as in "Limits per account".
- A package that keeps the path of a volume in a table of its own must make that known to the authors of packages that
  clear storage, today `sblk-leftovers`. Such a package looks for the volume in the tables of the platform, does not see
  those of other packages, and would delete it as left over.
- The platform keeps a plan of a statement for every length that a list in it (`in (:uuids)`) has had, about 600 bytes
  for each value and at most 2048 plans: with 5,000 VMs that was 16 MB for each change of their number. Ask for many
  in parts of 1024 and fill each part up with its last value to a power of two, as `Records.java` of
  `backup-capacity-limit` does.
- A script that was stopped half way runs again from its start, and the database keeps what it did before. Use statements
  that can run twice (`CREATE TABLE IF NOT EXISTS`, `CALL ADD_COLUMN`, `CALL CREATE_INDEX`); the packer names the
  others. A script that was delivered never changes: every platform keeps its checksum.
- The version before runs with the new tables too: on each node until it has switched, and again after an undone
  upgrade, as nothing takes a schema file back. In every schema file after the first add only tables, indexes and
  columns that may be null or have a default. The packer refuses (`earlier-version`) a table or column dropped or
  renamed, a new column `NOT NULL` without a default and a new unique key; it cannot see whether a `MODIFY` narrows a
  column. A change the version before cannot work with takes two releases: the first adds the new column or table and
  writes the old and the new one, the second uses the new one alone. The old one stays, an uninstall removes it.
- A version has only letters, digits, dots and hyphens; the packer and the install refuse any other.
- A plugin's table may carry a foreign key only onto the primary key of a platform resource table whose entity the
  contract lists, with `ON DELETE CASCADE`, the platform's own way to remove dependent rows (as `security-group-hits`
  does onto `SecurityGroupRuleVO` and `guest-partition-grow` onto `VmInstanceEO`): no foreign key onto another plugin's
  table or onto any other column. The packer and the install do not check this. Two consequences for a plugin author: a
  platform upgrade that drops such a table or this column is stopped before it starts, for the column also while the
  plugin is disabled, as MySQL drops no column a key names (any other change of the table is a hint to try the plugin
  afterwards); and a restore of an uninstall backup cannot bring back rows whose resource is gone:
  the resource stays deleted, and the dump, which mysqldump writes with foreign key checks off, puts such rows back
  pointing at nothing, where no cascade removes them.
- The statements of `lifecycle` may name a table or a column of the platform that a later version drops. The check before
  the upgrade then says so (it compares words, not the statements' meaning): the uninstall would stop at the statement,
  before it changes anything. Uninstall the plugin before the upgrade, or after it with a version that does without them.
- The tables of every installed plugin are read from their packages in the plugin repository.
  While one of those packages is missing or cannot be read, an install or upgrade whose schema files create a
  table that exists already, and the uninstall or data removal of a plugin with tables or API timeouts, are
  refused naming that package: bring the package back (`zstack-ctl plugin add`) first. So is an uninstall whose
  own schema files, or the platform's schema or config files in the war, cannot be read.
- The dialog 上传插件包 takes a package of at most 37 MB. Add a larger one with `zstack-ctl plugin add <file>`, as root,
  on every management node.
- Storing a package in the upload repository (`~zstack/plugin-repo`) under a file name it already holds replaces that
  file when its content differs and is not a package an installed plugin or this node's records refer to; otherwise
  the store is refused (`package <name> already exists in <folder>`; at an install, `another package named <name>
  already exists in <folder>`). This holds for `zstack-ctl plugin add` (which the API's upload and a node's sync from
  a peer run, under the uploaded file's name) and for an install (which keeps the installed package as
  `<id>-<version>.zpkg`). A replaced file may be the package a removal still needs (the one a removal record names, or
  the one whose data a rollback kept): that removal is then refused until those bytes are in the repository again.
- When a node cannot load a newly installed plugin, the management node undoes the install: `zstack-ctl plugin
  uninstall <id> --rollback` (the plugin leaves the desired state; its data is kept, no cleanup
  statement runs), every running node unloads it, and then `remove-data <id> --sha256 <the package installed>
  --created ...` removes, after a backup, what that very install created: the tables and schema history its
  migrations created and the config values and timeouts that did not exist before, each checked again to be that
  package's own, and, for a plugin with `lifecycle.cleanup` statements, the rows they delete (what its load made in
  platform tables). An install over what an earlier install left (the schema history exists) reports nothing
  created: its undo removes nothing but those rows of a plugin with cleanup statements (`--created ''`); the undo of
  an upgrade (back to the version installed before) removes nothing. An undo that removes nothing names in the
  install's error each node that did not follow, with the version it has and why; that node follows with the next
  install or uninstall of a plugin or when it starts again. As long as nodes have different versions the plugin list
  names them in the plugin's error. The install's error says the install is undone
  and, when that removal deleted something, what was removed, naming the backup file and the management node it is
  on; when nothing was left to remove, it adds nothing. Before that removal it makes the same check of every running
  node as an uninstall (above). If that removal cannot run (a node could not unload the plugin, still lists it,
  still has it loaded or does not answer) the data stays and the install's error says so, naming those nodes and
  why, and gives the undo's own removal: stop every management node, run `zstack-ctl plugin remove-data <id>
  --sha256 <sha256> --created <the names sent>`, then start them (`zsha2 stop-node` and `zsha2 start-node` on a
  zsha2 pair); not an uninstall through the platform (below). Installing the same package again, once the reason is gone
  (a full disk, a node that hangs), is the short way: that install takes over the data that stayed. If the
  removal runs and fails (its backup refused, a statement failed), a plugin with cleanup statements' error says its
  data may be partly removed (the statements run after the backup and before the tables are dropped), quotes
  zstack-ctl's error and gives the way that finishes it: stop every management node, run `zstack-ctl plugin
  remove-data <id> --sha256 <sha256> --created <the names sent>`, then start them (`zsha2 stop-node` and `zsha2
  start-node` on a zsha2 pair); not an uninstall through the platform, which takes the whole package's data, not
  only what the install created, and finds nothing without a schema history table. A plugin without them says the
  data is kept, with zstack-ctl's error, and gives the same removal (run again, it finishes what a stopped one
  left). When the undo itself does not finish after its rollback, the error says what is kept and gives the same
  two ways; when its rollback fails, it names none (the plugin may still be installed, and remove-data refuses an
  installed plugin).
- `zstack-ctl plugin uninstall <id> --rollback` by hand (to recover a node) keeps a plugin's data and runs none of its
  cleanup statements (above). zstack-ctl cannot unload a plugin from a running management node, so by hand its
  rollback is refused, with nothing changed, while a management node may still run the plugin (above): uninstall the
  plugin through the platform instead (which removes its data after a backup), or, to keep the data, stop those
  management nodes, run the rollback again, then start them (`zsha2 stop-node` and `zsha2 start-node` on a zsha2
  pair); the platform's uninstall is offered only when its checks pass (above). The data it keeps is removed in one of
  the two ways its output names (above): the platform's API uninstall when it finds the data, or `zstack-ctl plugin
  remove-data <id> --sha256 <sha256>` with every management node stopped.

## Disable and enable

An administrator can disable installed plugins and enable them again, one, several or all of them: on the tab 插件和模块,
through the API (`ChangeFeaturePluginState`, `PUT /zstack/v1/feature-plugins/actions` with
`{"changeFeaturePluginState": {"pluginIds": ["flow-meter"], "stateEvent": "disable"}}`), or on a management node with
`zstack-ctl plugin disable <id>,<id>` or `zstack-ctl plugin disable --all`, and `enable` in the same way. The command
needs the database alone: it works without the pages and the API, and while the management nodes are stopped. Every
running management node looks every 30 seconds what was changed by hand and follows it: within a minute, within two when
dozens of plugins are enabled at once.

- A disabled plugin stays installed and runs nowhere. The management nodes unload it without a restart, and the hosts,
  the cloud routers and the pages drop it as at an uninstall. Its tables, settings, secrets, API timeouts and roles
  stay, and so does what the users made with it: `lifecycle` neither refuses the disable nor cleans up. After a restart
  of a node and after an upgrade of the platform it is still disabled, and one that the new platform cannot run does
  not hold the upgrade up.
- On the hosts the uninstall handlers run and `sdk.data_dir` goes
  ([State of the agent part](#state-of-the-agent-part)). So the management node part gives the hosts what they need
  each time it starts, not only when it changes.
- A plugin that an enabled one requires (`requires.plugins`) is disabled together with that one or not at all, and no
  plugin is installed or enabled while one it requires is disabled. The driver of a storage in use cannot be disabled;
  `zstack-ctl` does it all the same and names the driver: the volumes on that storage cannot be used until it is enabled.
- A plugin whose hook still runs stays loaded on that management node. The answer names the node, and the node unloads
  the plugin once the hook is done. Its parts on the hosts and routers may be gone by then, and what the hook sends them
  is refused. A node that does not answer is named too and follows as soon as it can.
- What still uses it (contract 1.10): the window of 停用 and of 全部停用 lists it, for each type of object the first ten
  names and the number. A plugin names it in `lifecycle.usedBy` ([Loading and lifecycle](#loading-and-lifecycle)); one
  that does not is asked by the checks of its `lifecycle.inUseQueries`, and one with neither has nothing in the window.
  The list is there to be read: 停用 can be pressed from the start, and when there is no list within five seconds the
  window says so and that it does not matter for 停用. The same comes from `GET
  /zstack/v1/feature-plugins/disable-check?pluginIds=<id>` (administrators only) and from `zstack-ctl plugin disable
  <id> --check`, which changes nothing.
- An enable needs an answer of every running management node, or it changes nothing. A plugin that one of them cannot
  run is disabled again, with the ones that require it; the answer says why, and the others stay enabled.
- The installation of another version enables a disabled plugin. An uninstall takes a disabled plugin as any other and
  makes the checks of `lifecycle.inUseQueries`; its `PluginUsageChecker` is not loaded and not asked.

## When a plugin causes trouble

Look first. 许可证管理 (user menu at the top right) > 插件和模块 shows for each plugin whether it runs, the management nodes
with another version and up to 20 hosts that do not run its part, each with the reason; 查看物理机版本 lists every host.
Without the page, also while the management node is stopped:
`zstack-ctl plugin list` and `zstack-ctl plugin status <id>` on a management node.

A plugin that cannot start does not keep the platform from starting: it is left out, shown as `Failed` with the
reason, and an alarm names it. A hook that gives no answer lets the operation go on after its limit. So look for
another cause first when a management node does not start (`management-server.log`).

| What you want | What to do |
| --- | --- |
| switch a plugin off | 停用 on the page, or `zstack-ctl plugin disable <id>` on one management node. It stops on every management node, host and router within seconds from the page and within a minute by the command, nothing is restarted, its data and settings stay |
| switch all plugins off | 全部停用 on the page, or `zstack-ctl plugin disable --all` on one management node |
| switch it on again | 启用, or `zstack-ctl plugin enable <id>` (`--all` for every plugin). Dozens of plugins at once take one to two minutes. If it cannot run on a management node, it is off again and the page says why: the message shows two lines, click it to read all of it. In the list, rest the pointer on the state |
| remove it, its data may go | uninstall it on the page. Its data is saved in a file first, then deleted |
| go back to a version before | 回退版本 on the page, on the row of that version in 可安装的插件包 (upload its package first if it is not there), or `zstack-ctl plugin install <package of that version>.zpkg --allow-lower-version` on one management node. Every check of an install is made except that the version is higher: a package that does not fit any more is refused, and nothing changes. Nothing is restarted, data, settings and roles stay, and a later upgrade goes as usual. An author keeps the version directly before working with the newer tables, a still older one need not |
| a management node does not start, and its log names a plugin | on that node `zstack-ctl plugin disable <id>`, then start it: `zstack-ctl start`, on a pair `zsha2 start-node` |
| a package file is missing or damaged on a running management node | the list names the file, and the nodes that lack it when others have it. On each node that lacks it, as root, `zstack-ctl plugin add <file>` with the same package, then 启用 if the plugin is off, 停用 and 启用 if it is on: enabling a plugin that is on changes nothing. The name of the file has to end with `.zpkg`. It replaces a damaged file of the same name; if an installed plugin refers to other content under this name, give the file another name |
| one host does not run it | remove the cause named in the list, then reconnect that host |
| one router does not run it | remove the cause named in the list, then reconnect that router. A router whose system is not in `guestOsTypes` of the package takes no part of it |
| package files are lost on one node of a pair | nothing, the node gets them from the other one when it starts. 49 packages ran again 4 minutes after its server was up |
| package files are lost on both nodes, or on a single node | the platform starts without these plugins and names them, their data stays. `zstack-ctl plugin add <file>` with the same packages on one node, then start that node. 49 packages ran again on both nodes 8 minutes after that start. Put the files back before the hosts connect: a management node without them takes the plugins' parts, their rpm packages and their data folders off every host it deploys meanwhile. The trusted keys do not come back by themselves: copy `/var/lib/zstack/feature-plugins/keys/` too, a new package is refused without them |

The two commands need the database and nothing else: they work without the page and the API, and with the management
nodes stopped. A plugin stays off after a restart and after an upgrade of the platform until it is switched on.

### When an older database is restored

`zstack-ctl restore_mysql` brings the list of the plugins back with the database, and each management node follows it
when it starts: a plugin installed after the backup is gone together with its tables, one upgraded since runs in its
former version, whose package the repository keeps, settings and data are those of the backup. Nothing has to be done
for the plugins; install or upgrade again what came later. On a pair the command leaves both management nodes stopped:
`zsha2 start-node` on each. A restore also switches HA of the virtual machines off.

### When the upgrade of a pair was cut

`zsha2 upgrade-mn` upgrades one management node after the other and starts both at its end. If its terminal is closed
or its connection breaks before that, both management nodes stay stopped. The virtual machines go on running, the
databases too.

1. Do not start the finished node alone. `zsha2 start-node` refuses it with `MN_START_BLOCKED [DB_URL_MISMATCH]:
   DB.url must use database VIP <VIP>; correct DB.url and retry`: during the upgrade each node uses its own database,
   and only the end of the upgrade puts the shared address back.
2. On the node where you started it, run the same command again: `zsha2 upgrade-mn <installer>`. The VIP may have
   moved to the other node meanwhile, that does no harm.
3. If it ends with `installer precheck gate failed.` and says `Reason: /tmp/zstack_upgrade.lock exist. If no other
   upgrading operation, please manually remove /tmp/zstack_upgrade.lock.`, the first installation left this file
   behind on the node named above that line. Make sure that no installation runs there (`ps -ef | grep
   ZStack-Cloud-installer`), delete the file on that node (`rm /tmp/zstack_upgrade.lock`) and repeat step 2.
4. The command upgrades both nodes again from the start and takes as long as a whole upgrade. The plugins and their
   data are there again when it is through. The hosts are connected again up to ten minutes later. `zsha2 status` then
   shows `MN DB configuration: ready` and `MN status: Running` for both.

### When the disk of a management node is full

Below about 1 % of free space (5 GB on a disk of 500 GB) `zstack-ctl` refuses every command, also those that have
nothing to do with plugins: `There is not enough disk space available for zstack-ctl!`. `zsha2 stop-node` then ends
with `exit status 1` and `zsha2 start-node` with `MN_START_BLOCKED [DB_CONFIG_UNAVAILABLE]`. This is a check of the
platform itself. The management node runs on, and so do the plugins it has loaded; installs and upgrades of plugins
are refused and undone.

1. Make room first. These may go: installers of earlier versions (`/root/*.bin`), the older folders in
   `/usr/local/zstack/upgrade` (each holds the program from before one upgrade, about 3.6 GB; keep the newest), packed
   old logs (`management-server-*.gz` in `/usr/local/zstack/apache-tomcat/logs`, `*.gz` in `/var/log/zstack`), and
   older database backups in `/var/lib/zstack/mysql-backup` (keep the newest). Leave `/var/lib/mysql`,
   `/var/lib/zstack/feature-plugins` and `/usr/local/zstack/plugin-repo` alone.
2. On a pair run `zsha2 start-node` on that node when you had tried to stop it: the attempt ended the watch over the
   management node, and this starts it again.
3. Repeat what was refused. If the answer said that data of the plugin was kept, install the same package again, it
   takes the data over.

## Hosts that refuse or fail a plugin's kvmagent part

- The management nodes load a plugin first; then each node pushes its kvmagent part to the connected hosts it
  manages, and a host that is connecting or disconnected gets it from the kvm playbook when it connects. The other
  node may have run that playbook with other packages: the node that connects the host pushes what the host then
  lacks and takes out the part of a plugin that is disabled or uninstalled. What a host answers never fails or undoes
  the install or upgrade: "installed on the platform, not yet on every host" is a normal state, and the plugin list
  shows it.
- Both ways lay the same archive, which zstack-ctl cuts from the package: its files owned by root, each with its
  mode in the package less group and other write (644, or 755 for an executable, as usually packed); folders 755.
  The agent imports a plugin's modules without writing a bytecode cache, and first removes any `__pycache__` folder
  in the plugin's `kvmagent/` folder; a module imported later, from a function, is not covered, so a plugin imports
  its bundled libraries at module level.
- `kvmagent.packages: agent/rpms/{os}-{arch}/` (reserved) holds rpm files built for the hosts. They are installed when
  the plugin package is uploaded (`yum localinstall` without repositories) and when a host is deployed or added (the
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
  so the answer can come up to 15 seconds later for each of them. A push itself has 90 seconds and is repeated once when
  the host gives no answer at all; a host gets one push at a time. After an install or upgrade, a host that has not
  answered by then is listed as `Waiting` until its answer or its next connection; after an uninstall only a host that
  could not remove the plugin, or gave no answer to both tries, until it is reconnected.
- A host refuses the plugin (`Refused`) when its plugin contract does not satisfy the plugin
  (`requires.contract`), and fails it (`Failed`) when the plugin cannot start there. In both
  cases the host keeps the version it ran before: loaded, on disk and in its package record, so a kvmagent restart
  loads it again; after a refused or failed first install it runs nothing of the plugin. A later version the host
  accepts upgrades it as usual. Such a host is not reconnected: a connected host runs the platform's kvmagent, so
  a reconnect would not change its answer.
- A host the push did not reach (no answer, or it could not take the archive, e.g. dependency packages not
  installed at upload), or that could not stop or remove a plugin, is reconnected and gets its plugins from the kvm
  playbook (`Waiting` until then). A reconnect restarts the agent and would end the work that runs through it, so the
  management node waits until no task runs on the host and looks again every 30 seconds. A host that is always busy
  stays `Waiting` until somebody reconnects it. A late answer alone never reconnects a host.
- A host part has 6 seconds to load, for its imports and the `start()` of all its agents together, when the agent
  starts and when a plugin is pushed. A part that needs longer is `Failed` on that host with the reason
  `TimeoutError('the agent part did not load in 6 s')`: the host runs the version before again, or nothing of the
  plugin after a first install, and the other plugins load as usual. A load that was given up cannot be ended. It
  keeps one thread of the agent until it returns; the agent then calls the part's `stop()`, takes its paths off, and
  stops and loads the running version once more, because both versions may use the same rules or files on the host. So
  `start()` and `stop()` of a running version must be able to run again at any time.
- `start()` therefore only registers paths, hooks and collectors and starts a daemon thread of its own. Everything
  that can wait belongs in that thread: a service that starts, a lock, the network, libvirt.
- A host part has 10 seconds to stop, for the `stop()` of all its agents together. Let `stop()` set the event its
  thread waits on, join the thread with a limit of its own, and take the part's rules out of the host. If the part
  needs longer at an upgrade or uninstall, the host reports `the agent part loaded before did not stop in 10 s`
  (upgrade) or `the agent part did not stop in 10 s` (uninstall). The host is then connected again as soon as no task
  runs on it, which deploys its plugins anew and restarts the agent. Until then the new version runs after an upgrade;
  after an uninstall nothing of the part runs, only its files are still there. An exception in `stop()` is only
  logged, and the upgrade or uninstall goes on.
- `zstack-ctl plugin status <id>` (optionally `--json`) reads the desired package, local staging directory,
  pending data removal and latest matching backup. A matching backup name alone does not identify the current
  removal. For runtime details it calls `zstack-cli GetFeaturePlugins` with the existing local CLI session and
  a 30-second timeout. Without an authorized session or a compatible reply it shows unknown. The loaded flags
  are for the management node loader only. They do not establish that an agent or UI has started or stopped.
  Check host deployment before drawing that conclusion. `plugin list` is unchanged.
- The admin plugin list reports `loadedIdsByNode` from the loader of each answering management node. An empty
  list means that loader holds no plugins. `unknownNodes` names running nodes that failed to answer or did not
  supply loader information. Missing fields on an older platform also mean unknown. An installed record may outlive
  an unload, and a loader may still hold an unlisted plugin. The existing uninstall checks remain in force.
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
- A refusal's reason names the plugin contract of the host's kvmagent ("the plugin contract 1.9 of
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
  stream alike). The rule holds for every plugin, whatever its contract version, and it is checked when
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

### A plugin asks where it does not run

Autowire `PluginDeploymentQuery` into a bean of the plugin; like `RouterPluginCommands` it is bound to the plugin at
injection. `notRunning(kind, uuids, completion)` takes `HOST` or `ROUTER` and the hosts or routers in question, for
example those a new setting is meant for, and answers `uuid`, `name`, `state` and `reason` of each on which the
plugin's part is not known to run. All of them, while the plugin list shows at most 20.

| `state` | Host | Router |
| --- | --- | --- |
| `Refused` | cannot take the plugin or refused it | cannot take the plugin or refused it |
| `Failed` | did not load it | its program ended, or the router did not confirm the set |
| `Waiting` | not connected, or did not answer yet | did not acknowledge the set yet, or its management node has not reported |
| `Unbound` | no KVM host, or unknown | not reached since the plugin was installed, or unknown |

```java
@Autowired
private PluginDeploymentQuery deployment;

void missing(List<String> hostUuids, ReturnValueCompletion<List<String>> completion) {
    deployment.notRunning(PluginDeploymentQuery.HOST, hostUuids,
            new ReturnValueCompletion<List<Map<String, String>>>(completion) {
        @Override
        public void success(List<Map<String, String>> hosts) {
            completion.success(hosts.stream().map(host -> host.get("name") + ": " + host.get("reason"))
                    .collect(Collectors.toList()));
        }

        @Override
        public void fail(ErrorCode error) {
            completion.fail(error);
        }
    });
}
```

No row means that the part runs there. That includes one that refused an update and keeps running the version before, an
HA backup whose program is stopped on purpose, and a router that ran the plugin before it was switched off. Decide by
`state`; `reason` is a text to show. The answer comes on another thread, for routers after the other management nodes
have answered, and a silent node takes ten seconds. A plugin without a part for that kind gets a failure, and so does a
question whose states cannot be read.

**Which version a host runs (contract 1.10).** `hostVersions(hostUuids, completion)` answers one row for every host asked
about, those included where the part runs: `uuid`, `name`, `state`, `version`, `wantedVersion` and `reason`. `state` is
`Loaded` where the installed version runs, otherwise one of the table above. `version` is the one that runs: a host that
refused an update has the version before, and there is none where nothing runs or where it is not known, as on a host
that is not connected. The administrator sees the same on the tab 插件和模块, in 查看物理机版本 of a plugin that has a part
for hosts, and gets it from `GET /zstack/v1/feature-plugins/<id>/hosts`.

## Loading and lifecycle

- `lifecycle` in `plugin.yaml` keeps a plugin installed while its data is in use and deletes the data it made for itself:
  ```
  lifecycle:
    usedBy:            # what 停用 lists as still using the plugin; it keeps nothing from being disabled or uninstalled
      - type: {zh-CN: "云主机", en-US: "VM instance"}
        sql: "SELECT v.name FROM VmInstanceVO v, SystemTagVO t WHERE t.resourceUuid = v.uuid AND t.tag = '…'"
    inUseQueries:      # data that keeps the plugin installed; {rows} lists up to ten rows found
      - sql: "SELECT p.name FROM IAM2ProjectVO p, IAM2ProjectAttributeVO a WHERE ..."
        message: {zh-CN: "以下项目使用了…，请先…：{rows}", en-US: "These projects use … : {rows}"}
    cleanup:           # data deleted when the plugin is uninstalled, not when it is upgraded
      - "DELETE FROM EventSubscriptionVO WHERE uuid IN ('…')"
  ```
  Each entry is one statement (`SELECT` or `DELETE`) without `; " ` $ \`: the mysql command line gets it inside a
  double-quoted shell argument. The checks run when the uninstall is asked for (the License page's confirmation,
  `GET /feature-plugins/{id}/uninstall-check`, `zstack-ctl plugin uninstall <id> --check`) and again before it starts.
- Contract 1.10: an entry of `lifecycle.usedBy` has the type of the objects in both page locales and a `SELECT` of their
  names, one row for each object: the window shows the names as the rows give them, so select the name a user knows, not
  a uuid. A plugin whose `inUseQueries` find the same objects needs no `usedBy`; give those entries the same `type`,
  otherwise the window shows names and number without it. Earlier platforms ignore both.
- A check gives its `message` as one text or as the text in each page locale (other locales are let through).
  The packer and zstack-ctl refuse every other message (an empty text, a list, a number, a bool, a map without both
  locales or with an empty or non-text value), a check without a message and a statement that is not one `SELECT`. The
  uninstall check answers such a check's `message` in zh-CN and `messages` with both; the License page shows its
  locale's text.
- A `lifecycle.cleanup` statement is `DELETE FROM <table>` or `DELETE FROM <table> WHERE <condition>`, one per
  entry, without `WHERE` only on a table the plugin's schema files create, and without `SELECT`,
  `USING`, `JOIN`, `ORDER BY`, `LIMIT` (outside `'…'` literals), `#`, `;`, `"`, `` ` ``, `$` or `\`: the rows it
  deletes are fixed by its table and its condition, so the removal's backup can hold them before it runs. Not
  covered: a non-deterministic condition (`NOW()` and the like, `RAND()`, `UUID()`, a user variable), whose rows the
  dump and the delete may differ on.
  The packer and zstack-ctl refuse another form, with `--` and `/* */` comments taken out first.
- A management node gives a plugin 120 seconds for each step of its load (the construction of its beans, each
  `Component.start()`, each `managementNodeReady()`), at an install as at a start, and 30 seconds for each
  `Component.stop()` and for closing its beans. The steps run on a thread of the platform. What the platform reads from
  the plugin while it loads (paths, message classes, event namespaces, positions) has no limit: return constants.
- A step that throws or does not come back within its limit fails the plugin. At the start of a node the plugin is left
  `Failed` with the reason, the node starts without it, and half a minute later the alarm "Feature Plugin Load Failed"
  names every plugin that did not load. An install fails and is undone. While the step still hangs, the same package is refused at once; a
  corrected package loads without a restart of the node. What the step registers later is taken off when it ends.
- The nodes of a pair do not unload a plugin at the same moment. A message of the plugin to a node that has unloaded it
  gets no answer, and an answer to such a node is lost too: the log there has `unable to parse message from HTTP`, and
  the sender waits for the whole timeout of its message. So let `stop()` answer those who still wait for one (the bean
  needs `Component` in the Spring XML, see [Start a plugin](#start-a-plugin)), and each of them once: the answer of the
  other node can come at the same moment.
- The `managementNodeReady()` of the plugins run after those of the platform, once at each start of a node; of a plugin
  loaded into a running node, at the end of its load.
- An install changes nothing when another running management node does not answer within ten seconds, and a change waits
  at most five minutes for the other node. A node that missed a change catches up within a minute or two; while the
  version it should run cannot be had, it keeps the one it runs until the next operation on any package.
- When an install was killed and the same package is refused because its files are not on this node, `zstack-ctl plugin
  reconcile` lays them out.

## Test

- zpkg_tool: `python3 -m unittest test_zpkg_tool` in this directory, with zstack-utility beside this repository or
  named in `ZPKG_TEST_UTILITY_REPO`.
- kvmagent part of the example:
  `PYTHONPATH=src/main/zpkg/agent/kvmagent python3 -m unittest discover -s src/test/python` in `examples/net-probe`.
- In addition to the WAR's `WEB-INF/classes/featurePluginKeys/`, the control tool reads local publisher public
  keys from `<dataDir>/feature-plugins/keys/*.pem` at package verification. Provision the same files on each
  management node. Use a real directory and regular files owned by root or the control tool's effective user,
  without group or other write access (directory 0755, files 0644). The management node runs as user `zstack` and
  must be able to read them: it sends the same keys to the VPC routers, and without them no router takes a plugin.
  Keep private signing keys off the management nodes.
- To revoke either kind of publisher key, list its SHA-256 fingerprint as 64 hexadecimal digits on a line of
  `<dataDir>/feature-plugins/keys/revoked.sha256`. Fingerprint the DER public key emitted by
  `openssl pkey -pubin -in publisher.pem -outform DER`. Renaming a key does not change its fingerprint.
  Invalid lists fail verification. Removing a local key alone leaves any built-in copy trusted.
  Revocation affects future signature checks. It does not unload running code. The existing development
  setting `featurePlugin.allowUnsigned = true` bypasses all signature checks including revocation.
- Install and uninstall through the License page or the API: an installation that a management node cannot load is undone
  there. The running management nodes follow `zstack-ctl plugin install` within a minute or two, and a plugin they cannot
  load stays in the list as Failed.
