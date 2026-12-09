package org.zstack.header.identity

import org.zstack.header.identity.StatementEffect

doc {

	title "在这里输入结构的名称"

	field {
		name "name"
		desc "资源名称"
		type "String"
		since "0.6"
	}
	ref {
		name "effect"
		path "org.zstack.header.identity.PolicyStatement.effect"
		desc "null"
		type "StatementEffect"
		since "0.6"
		clz StatementEffect.class
	}
	field {
		name "principals"
		desc ""
		type "List"
		since "0.6"
	}
	field {
		name "actions"
		desc ""
		type "List"
		since "0.6"
	}
	field {
		name "resources"
		desc ""
		type "List"
		since "0.6"
	}
	field {
		name "targetResourceTypes"
		desc "目标资源类型范围。适用于支持资源类型授权的单个 Allow 操作；不填写表示原有不限定类型的授权，显式列表不能为空。"
		type "List"
		since "4.4.52"
	}
}
