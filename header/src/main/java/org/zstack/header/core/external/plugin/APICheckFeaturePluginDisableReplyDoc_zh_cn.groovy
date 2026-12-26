package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.FeaturePluginUsage
import org.zstack.header.errorcode.ErrorCode

doc {

	title "还在使用功能插件的对象"

	ref {
		name "usages"
		path "org.zstack.header.core.external.plugin.APICheckFeaturePluginDisableReply.usages"
		desc "每个插件的每类对象一项；没有说明哪些对象使用它的插件没有对应的项"
		type "List"
		since "5.7.0"
		clz FeaturePluginUsage.class
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.7.0"
	}
	ref {
		name "error"
		path "org.zstack.header.core.external.plugin.APICheckFeaturePluginDisableReply.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.7.0"
		clz ErrorCode.class
	}
}
