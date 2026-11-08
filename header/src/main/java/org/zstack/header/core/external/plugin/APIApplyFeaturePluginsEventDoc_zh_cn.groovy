package org.zstack.header.core.external.plugin

import org.zstack.header.errorcode.ErrorCode

doc {

	title "重启管理节点使功能插件生效"

	field {
		name "estimatedSeconds"
		desc "预计重启所有管理节点所需的秒数"
		type "int"
		since "5.5.48"
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.5.48"
	}
	ref {
		name "error"
		path "org.zstack.header.core.external.plugin.APIApplyFeaturePluginsEvent.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.5.48"
		clz ErrorCode.class
	}
}
