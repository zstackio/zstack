package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.FeaturePluginInventory
import org.zstack.header.core.external.plugin.FeaturePluginApplyResult
import org.zstack.header.errorcode.ErrorCode

doc {

	title "获取功能插件"

	ref {
		name "inventories"
		path "org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply.inventories"
		desc "已安装的功能插件列表"
		type "List"
		since "5.5.48"
		clz FeaturePluginInventory.class
	}
	ref {
		name "lastApply"
		path "org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply.lastApply"
		desc "本管理节点记录的最近一次重启管理节点使插件生效的结果，没有时为空"
		type "FeaturePluginApplyResult"
		since "5.5.48"
		clz FeaturePluginApplyResult.class
	}
	field {
		name "contractVersion"
		desc "本平台提供的插件契约版本"
		type "String"
		since "5.7.0"
	}
	field {
		name "loadedIdsByNode"
		desc "各管理节点当前已加载的插件ID：键为管理节点UUID，值为插件ID列表；没有应答的管理节点不在其中"
		type "Map"
		since "5.7.0"
	}
	field {
		name "unknownNodes"
		desc "没有应答加载状态的管理节点"
		type "List"
		since "5.7.0"
	}
	field {
		name "routerRemovalCount"
		desc "仍在从云路由器上卸除插件的数量"
		type "Integer"
		since "5.7.0"
	}
	field {
		name "routerRemovals"
		desc "仍在从云路由器上卸除的插件明细"
		type "List"
		since "5.7.0"
	}
	field {
		name "routerStatusUnavailable"
		desc "云路由器上的插件状态暂时取不到时为true"
		type "Boolean"
		since "5.7.0"
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.5.48"
	}
	ref {
		name "error"
		path "org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.5.48"
		clz ErrorCode.class
	}
}
