package com.az.notes.domain.ai

/** 工具定义（§5.1）：三协议 adapter 把 [parametersJson] 嵌入各自工具格式。 */
data class ToolSpec(
    val name: String,
    val description: String,
    /** JSON Schema 字符串（object 类型）。 */
    val parametersJson: String
)

/** 内置只读工具集（限定当前仓库；描述面向模型，中文）。 */
object ToolSpecs {
    const val LIST_NOTES = "list_notes"
    const val READ_NOTE = "read_note"
    const val SEARCH_NOTES = "search_notes"

    val ALL: List<ToolSpec> = listOf(
        ToolSpec(
            name = LIST_NOTES,
            description = "列出当前仓库中某个目录下的子目录与笔记（含相对路径、大小、修改时间），" +
                "最多向下展开 3 层。dir 为仓库内相对路径（如 folder/sub），省略或传空串表示从仓库根开始。",
            parametersJson =
                """{"type":"object","properties":{"dir":{"type":"string","description":"仓库内相对目录路径，省略表示仓库根"}},"required":[]}"""
        ),
        ToolSpec(
            name = READ_NOTE,
            description = "读取当前仓库中某篇笔记的正文。path 为仓库内相对路径（如 folder/note.md）。" +
                "单次最多返回 32768 字符，超出时可用 offset（起始行号，从 1 开始）与 limit（行数）分段继续读取。",
            parametersJson =
                """{"type":"object","properties":{"path":{"type":"string","description":"仓库内相对路径"},"offset":{"type":"integer","description":"起始行号（从 1 开始），可选"},"limit":{"type":"integer","description":"读取行数，可选"}},"required":["path"]}"""
        ),
        ToolSpec(
            name = SEARCH_NOTES,
            description = "在当前仓库的全部笔记中搜索（匹配文件名与正文）。query 支持用空格或逗号分隔多个候选词，" +
                "任一词命中即可返回，命中词越多、标题命中排序越靠前。为兼顾同义改写与不同表达习惯，" +
                "建议一次传入 3~6 个候选词（最多 10 个）：可包含同义/近义表达、书面语与口语/网络用语、" +
                "上位/下位概念、相关人物/地点/项目/事件、别名/缩写/全称、中英文及可能出现的日期或标题关键词，" +
                "不要只传用户原句。返回 JSON 数组，每项包含 path（笔记相对路径）、snippet（正文命中片段，" +
                "仅标题命中时省略）、matched（命中的查询词列表）与 score（相关度分）。" +
                "结果按相关度排序，可能包含部分相关候选；用户通常需要的是相关内容而非精确命中，" +
                "即使未完全匹配也应结合片段整理相关结果或提出放宽建议。",
            parametersJson =
                """{"type":"object","properties":{"query":{"type":"string","description":"搜索词，建议空格分隔 3~6 个同义/相关候选词（最多 10 个）"}},"required":["query"]}"""
        )
    )
}
