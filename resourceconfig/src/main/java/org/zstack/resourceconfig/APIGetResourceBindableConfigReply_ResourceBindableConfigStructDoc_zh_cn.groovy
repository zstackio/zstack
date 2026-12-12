package org.zstack.resourceconfig



doc {

	title "可配置的资源高级设置"

	field {
		name "name"
		desc "设置名称"
		type "String"
		since "3.4.0"
	}
	field {
		name "category"
		desc "设置类型"
		type "String"
		since "3.4.0"
	}
	field {
		name "description"
		desc "设置的详细描述"
		type "String"
		since "3.4.0"
	}
	field {
		name "bindResourceTypes"
		desc "设置可绑定的资源类型"
		type "List"
		since "3.4.0"
	}
	field {
		name "secret"
		desc "是否为敏感设置：插件声明为 secret 的设置为 true，其余设置不返回该字段"
		type "Boolean"
		since "5.7.0"
	}
}
