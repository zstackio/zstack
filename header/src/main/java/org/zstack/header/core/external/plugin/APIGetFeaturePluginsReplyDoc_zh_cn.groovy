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
