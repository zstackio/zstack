package org.zstack.header.core.external.plugin

import java.lang.Boolean

doc {

	title "功能插件包"

	field {
		name "path"
		desc "插件包在插件仓库中的路径"
		type "String"
		since "5.5.48"
	}
	field {
		name "source"
		desc "插件包来源：iso（随安装介质提供）或upload（用户上传）"
		type "String"
		since "5.5.48"
	}
	field {
		name "id"
		desc "插件ID"
		type "String"
		since "5.5.48"
	}
	field {
		name "name"
		desc "插件名称"
		type "String"
		since "5.5.48"
	}
	field {
		name "category"
		desc "插件分类，如network"
		type "String"
		since "5.5.48"
	}
	field {
		name "version"
		desc "插件版本"
		type "String"
		since "5.5.48"
	}
	field {
		name "installed"
		desc "该插件（任一版本）是否已安装"
		type "Boolean"
		since "5.5.48"
	}
	field {
		name "sha256"
		desc "插件包的SHA256校验值"
		type "String"
		since "5.5.48"
	}
	field {
		name "desired"
		desc "已安装的是否正是这个插件包"
		type "Boolean"
		since "5.5.48"
	}
	field {
		name "licenseAddon"
		desc "插件需要的许可证模块，为空表示不需要许可证"
		type "String"
		since "5.5.48"
	}
	field {
		name "error"
		desc "插件包无法读取或校验不通过的原因"
		type "String"
		since "5.5.48"
	}
	field {
		name "activation"
		desc "生效方式：R（重启管理节点后生效）、H（热加载）"
		type "String"
		since "5.5.48"
	}
	field {
		name "type"
		desc "类型：plugin（功能插件）、module（模块包，替换平台某个模块的文件）"
		type "String"
		since "5.5.48"
	}
	field {
		name "module"
		desc "模块包替换的平台模块，功能插件为空"
		type "String"
		since "5.5.48"
	}
	field {
		name "incompatible"
		desc "插件包不能装在当前平台构建上的原因（例如平台升级前上传的包），为空表示可以安装"
		type "String"
		since "5.5.48"
	}
	field {
		name "requires"
		desc "插件依赖的插件或模块包：每项含 id、version（版本要求，如 >=5.5.48.157.1，可为空）；模块包的 id 以 -module 结尾"
		type "List"
		since "5.5.48"
	}
	field {
		name "routerArchitectures"
		desc "插件的云路由器部分支持的CPU架构，没有路由器部分时为空"
		type "List"
		since "5.7.0"
	}
	field {
		name "routerGuestOsTypes"
		desc "插件的云路由器部分支持的路由器操作系统，没有路由器部分时为空"
		type "List"
		since "5.7.0"
	}
	field {
		name "routerContract"
		desc "插件的云路由器部分要求的路由器契约版本，没有路由器部分时为空"
		type "String"
		since "5.7.0"
	}
	field {
		name "platformActions"
		desc "插件页面声明调用的平台操作，为API类的全名"
		type "List"
		since "5.7.0"
	}
}
