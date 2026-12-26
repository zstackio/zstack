package org.zstack.header.core.external.plugin

import org.zstack.header.errorcode.ErrorCode

doc {

	title "每台物理机上运行的功能插件版本"

	field {
		name "hosts"
		desc "每台物理机一项：uuid、name、state（Loaded 运行应有的版本、Waiting 等待连接时部署、Refused 拒绝、Failed 加载失败）、version（正在运行的版本，没有运行或不清楚时无）、wantedVersion（应有的版本）、reason（原因，Loaded 时无）"
		type "List"
		since "5.7.0"
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.7.0"
	}
	ref {
		name "error"
		path "org.zstack.header.core.external.plugin.APIGetFeaturePluginHostsReply.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.7.0"
		clz ErrorCode.class
	}
}
