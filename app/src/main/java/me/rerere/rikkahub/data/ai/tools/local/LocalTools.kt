package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.ai.core.Tool

class LocalTools {
    val javascriptTool by lazy { buildJavascriptTool() }

    val timeTool by lazy { buildTimeInfoTool() }

    val askUserTool by lazy { buildAskUserTool() }

    val chartDisplayTool by lazy { buildChartDisplayTool() }

    fun getTools(options: List<LocalToolOption>): List<Tool> = buildList {
        if (LocalToolOption.JavascriptEngine in options) add(javascriptTool)
        if (LocalToolOption.TimeInfo in options) add(timeTool)
        if (LocalToolOption.AskUser in options) add(askUserTool)
        if (LocalToolOption.ChartDisplay in options) add(chartDisplayTool)
    }
}
