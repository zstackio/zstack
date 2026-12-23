package org.zstack.header.core.external.plugin

import java.lang.Integer

doc {

	title "功能插件"

	field {
		name "id"
		desc "插件ID"
		type "String"
		since "5.5.48"
	}
	field {
		name "name"
		desc "插件名称"
		type "String"
		since "5.5.48"
	}
	field {
		name "category"
		desc "插件分类，如network"
		type "String"
		since "5.5.48"
	}
	field {
		name "version"
		desc "插件版本"
		type "String"
		since "5.5.48"
	}
	field {
		name "status"
		desc "插件状态：Loaded（已加载）、Failed（加载失败）、Incompatible（与当前平台不兼容）、PackageMissing（缺少插件包）、Unlicensed（未获许可）、PendingRestart（重启管理节点后生效）"
		type "String"
		since "5.5.48"
	}
	field {
		name "error"
		desc "插件未能加载的原因"
		type "String"
		since "5.5.48"
	}
	field {
		name "sha256"
		desc "插件包的SHA256校验值"
		type "String"
		since "5.5.48"
	}
	field {
		name "licenseAddon"
		desc "插件需要的许可证模块，为空表示不需要许可证"
		type "String"
		since "5.5.48"
	}
	field {
		name "deployingHosts"
		desc "没有运行插件当前物理机部分的物理机数量：等待连接时补装的，以及拒绝或加载失败的"
		type "Integer"
		since "5.5.48"
	}
	field {
		name "deployingRouters"
		desc "没有运行插件当前路由器部分的云路由器数量"
		type "Integer"
		since "5.7.0"
	}
	field {
		name "routerStates"
		desc "其中部分云路由器的状态和原因"
		type "List"
		since "5.7.0"
	}
	field {
		name "hostStates"
		desc "其中最多 20 台物理机，拒绝或加载失败的在前：每项含 hostUuid、hostName、state（Waiting 等待连接时补装、Refused 拒绝、Failed 加载失败）、version（物理机仍在运行的版本，没有则无）、reason（原因）"
		type "List"
		since "5.5.48"
	}
	field {
		name "hostHealth"
		desc "已连接物理机最近一次上报的插件健康状态：每项含 hostUuid、hostName、health、version、checkedAt"
		type "List"
		since "5.7.0"
	}
	field {
		name "activation"
		desc "生效方式：R（重启管理节点后生效）、H（热加载）"
		type "String"
		since "5.5.48"
	}
	field {
		name "pendingAction"
		desc "状态为PendingRestart时，重启管理节点后要做的操作：install（安装）、upgrade（升级）、uninstall（卸载）"
		type "String"
		since "5.5.48"
	}
	field {
		name "appliedNodes"
		desc "只有部分管理节点等待重启时，已运行这次变更的管理节点IP（它们单独重启过）"
		type "List"
		since "5.5.48"
	}
	field {
		name "type"
		desc "类型：plugin（功能插件）、module（模块包，替换平台某个模块的文件）"
		type "String"
		since "5.5.48"
	}
	field {
		name "module"
		desc "模块包替换的平台模块，功能插件为空"
		type "String"
		since "5.5.48"
	}
	field {
		name "requires"
		desc "插件依赖的插件或模块包：每项含 id、version（版本要求，如 >=5.5.48.157.1，可为空）；模块包的 id 以 -module 结尾"
		type "List"
		since "5.5.48"
	}
	field {
		name "declaredDefaults"
		desc "插件为平台全局设置声明的默认值：每项含 category、name、value、inEffect（是否生效：同一组设置都未修改过时为 true，否则为 false）；没有时为空"
		type "List"
		since "5.7.0"
	}
}
