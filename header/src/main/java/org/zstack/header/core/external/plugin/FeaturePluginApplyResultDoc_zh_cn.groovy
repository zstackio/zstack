package org.zstack.header.core.external.plugin

import java.lang.String

doc {

	title "重启管理节点使功能插件生效的结果"

	field {
		name "startedAt"
		desc "开始时间"
		type "String"
		since "5.5.48"
	}
	field {
		name "finishedAt"
		desc "结束时间，为空表示仍在进行"
		type "String"
		since "5.5.48"
	}
	field {
		name "nodes"
		desc "每个管理节点的结果：键为管理节点IP，值为ok或失败原因"
		type "Map"
		since "5.5.48"
	}
}
