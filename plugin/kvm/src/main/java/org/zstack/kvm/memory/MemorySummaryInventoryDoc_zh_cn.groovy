package org.zstack.kvm.memory

import java.lang.Long

doc {

	title "内存优化汇总"

	ref {
		name "hosts"
		path "org.zstack.kvm.memory.MemorySummaryInventory.hosts"
		desc "请求带hostUuids时返回，每台物理机一项，含节省量指标、数据质量和采样时间；未带hostUuids时为空。"
		type "List"
		since "5.7.0"
		clz MemoryHostSavingsInventory.class
	}

	field {
		name "formulaVersion"
		desc "节省量计算公式版本。"
		type "String"
		since "5.7.0"
	}
	field {
		name "sampleTime"
		desc "样本时间，Unix epoch毫秒。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "totalSavedEstimateBytes"
		desc "同页合并、内存压缩和交换盘的估算节省量合计，单位为字节。有效负值不截断。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "ksmOrdinaryBytes"
		desc "同页合并节省量（不含零页），单位字节。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "ksmZeroBytes"
		desc "零页合并节省量，单位字节。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "ksmTotalBytes"
		desc "同页合并节省合计，单位字节。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "zramBytes"
		desc "内存压缩节省合计（估算），单位字节。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "zramNormalBytes"
		desc "内存压缩中常驻内存、未转存到磁盘部分的节省量，单位字节。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "zramWritebackBytes"
		desc "当前转存到磁盘的逻辑数据量，单位字节；不是累计写入IO。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "diskSwapBytes"
		desc "当前交换盘承载的逻辑数据量（字节），已计入 totalSavedEstimateBytes。未知时为空。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "expectedHosts"
		desc "本次汇总范围内预期Host数。"
		type "int"
		since "5.7.0"
	}
	field {
		name "coveredHosts"
		desc "具备有效指标覆盖的Host数。"
		type "int"
		since "5.7.0"
	}
	field {
		name "quality"
		desc "汇总质量和覆盖状态。"
		type "String"
		since "5.7.0"
	}
	field {
		name "reason"
		desc "监控查询只得到部分结果时的原因码，例如 MONITORING_QUERY_PARTIAL（部分管理节点的监控查询失败）；完整时为空。"
		type "String"
		since "5.7.0"
	}
	field {
		name "metricCoverage"
		desc "各指标覆盖质量细节，每项含expectedHosts、coveredHosts和quality。quality取值：Fresh（范围内Host均有有效值）、Partial（部分Host有有效值，数值和coveredHosts只含这些Host）、Missing（没有有效值，包括内核不支持与未采样或采集失败混合）、Disabled（机制已关闭，值为0）、Unknown（汇总溢出）；ksmZeroBytes另有Unsupported：范围非空且所有Host的内核都不提供零页计数，此时ksmTotalBytes不完整。"
		type "Map"
		since "5.7.0"
	}
	field {
		name "currentStatus"
		desc "新鲜状态样本中各状态的Host数量；不从过期样本推断。"
		type "Map"
		since "5.7.0"
	}
	field {
		name "currentStatusSampleTime"
		desc "状态计数样本时间，Unix epoch毫秒。"
		type "Long"
		since "5.7.0"
	}
	field {
		name "currentStatusTtlMillis"
		desc "状态样本有效期，单位毫秒。"
		type "Long"
		since "5.7.0"
	}
}
