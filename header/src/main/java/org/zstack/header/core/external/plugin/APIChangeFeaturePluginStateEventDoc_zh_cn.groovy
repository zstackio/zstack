package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.FeaturePluginInventory
import org.zstack.header.errorcode.ErrorCode

doc {

	title "功能插件的状态变更结果"

	ref {
		name "inventories"
		path "org.zstack.header.core.external.plugin.APIChangeFeaturePluginStateEvent.inventories"
		desc "变更状态的功能插件列表"
		type "List"
		since "5.7.0"
		clz FeaturePluginInventory.class
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.7.0"
	}
	ref {
		name "error"
		path "org.zstack.header.core.external.plugin.APIChangeFeaturePluginStateEvent.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.7.0"
		clz ErrorCode.class
	}
}
