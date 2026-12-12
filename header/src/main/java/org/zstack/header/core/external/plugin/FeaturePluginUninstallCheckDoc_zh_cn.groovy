package org.zstack.header.core.external.plugin

import java.lang.String

doc {

	title "功能插件卸载检查查到的数据"

	field {
		name "message"
		desc "卸载前需要处理的事项，含查到的数据"
		type "String"
		since "5.5.48"
	}
	field {
		name "messages"
		desc "各页面语言（zh-CN、en-US）的事项，插件给出两种语言时才有"
		type "Map"
		since "5.7.0"
	}
	field {
		name "rows"
		desc "查到的数据，最多10行"
		type "List"
		since "5.5.48"
	}
}
