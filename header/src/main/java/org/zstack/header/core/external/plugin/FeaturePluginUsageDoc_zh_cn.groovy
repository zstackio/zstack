package org.zstack.header.core.external.plugin

import java.lang.String

doc {

	title "还在使用功能插件的一类对象"

	field {
		name "pluginId"
		desc "功能插件ID"
		type "String"
		since "5.7.0"
	}
	field {
		name "type"
		desc "各页面语言（zh-CN、en-US）的对象类型，插件给出时才有"
		type "Map"
		since "5.7.0"
	}
	field {
		name "names"
		desc "对象的名称，最多10个"
		type "List"
		since "5.7.0"
	}
	field {
		name "total"
		desc "对象的数量，没有查到时为0"
		type "int"
		since "5.7.0"
	}
	field {
		name "error"
		desc "无法查询时的原因，此时没有对象"
		type "String"
		since "5.7.0"
	}
}
