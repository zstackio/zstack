package org.zstack.core.config

import java.lang.Long
import java.lang.Long

doc {

	title "全局配置可选参数的数据结构"

	field {
		name "validValue"
		desc ""
		type "List"
		since "4.4.0"
	}
	field {
		name "numberGreaterThan"
		desc ""
		type "Long"
		since "4.4.0"
	}
	field {
		name "numberLessThan"
		desc ""
		type "Long"
		since "4.4.0"
	}
	field {
		name "numberGreaterThanOrEqual"
		desc "大于等于"
		type "Long"
		since "5.2.0"
	}
	field {
		name "numberLessThanOrEqual"
		desc "小于等于"
		type "Long"
		since "5.2.0"
	}
	field {
		name "secret"
		desc "是否为敏感设置：插件声明为 secret 的设置为 true，其余设置不返回该字段"
		type "Boolean"
		since "5.7.0"
	}
}
