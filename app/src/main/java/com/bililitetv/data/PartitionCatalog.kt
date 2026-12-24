package com.bililitetv.data

data class PartitionItem(val rid: Int, val name: String)

object PartitionCatalog {
    val items: List<PartitionItem> = listOf(
        PartitionItem(1, "动画"),
        PartitionItem(4, "游戏"),
        PartitionItem(36, "知识"),
        PartitionItem(188, "科技"),
        PartitionItem(3, "音乐"),
        PartitionItem(181, "影视"),
        PartitionItem(177, "纪录片"),
        PartitionItem(211, "美食"),
        PartitionItem(160, "生活"),
        PartitionItem(119, "鬼畜"),
        PartitionItem(223, "汽车"),
        PartitionItem(234, "运动"),
        PartitionItem(217, "动物圈"),
        PartitionItem(155, "时尚"),
        PartitionItem(202, "资讯")
    )
}
