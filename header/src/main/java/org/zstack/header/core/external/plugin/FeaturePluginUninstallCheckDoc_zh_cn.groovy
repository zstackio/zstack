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
		name "rows"
		desc "查到的数据，最多10行"
		type "List"
		since "5.5.48"
	}
}
