package org.zstack.header.core.external.plugin

import java.lang.String
import org.zstack.header.core.external.plugin.FeaturePluginUninstallCheck
import org.zstack.header.errorcode.ErrorCode

doc {

	title "功能插件卸载检查结果"

	field {
		name "refusals"
		desc "数据以外拒绝卸载的原因：依赖它的插件、卸载策略、正在使用等"
		type "List"
		since "5.5.48"
	}
	ref {
		name "checks"
		path "org.zstack.header.core.external.plugin.APICheckFeaturePluginUninstallReply.checks"
		desc "卸载检查查到的数据，每一项都使插件不能卸载"
		type "List"
		since "5.5.48"
		clz FeaturePluginUninstallCheck.class
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.5.48"
	}
	ref {
		name "error"
		path "org.zstack.header.core.external.plugin.APICheckFeaturePluginUninstallReply.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.5.48"
		clz ErrorCode.class
	}
}
