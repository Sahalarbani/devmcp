package com.arbdevai.devmcp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.core.cartesian.layer.ColumnCartesianLayer
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberColumnCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.columnSeries
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoZoomState
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.common.fill
import com.patrykandpatrick.vico.core.common.shader.ShaderProvider
import com.patrykandpatrick.vico.compose.common.component.rememberLineComponent

/**
 * Chart library Vico (Maven Central, com.patrykandpatrick.vico
 * compose-m3) untuk Aktivitas Network, sparkline ring, dan batang
 * Statistik: kurva kubik mulus bergelombang + gradasi isi seperti
 * referensi. Scroll/zoom chart dimatikan supaya gestur tidak
 * bentrok dengan pager antar tab dan scroll vertikal.
 */

@Composable
fun AreaChartVico(
    down: List<Float>,
    up: List<Float>,
    downColor: Color,
    upColor: Color,
    modifier: Modifier = Modifier,
) {
    val modelProducer = remember { CartesianChartModelProducer() }
    LaunchedEffect(down, up) {
        modelProducer.runTransaction {
            lineSeries {
                series(down.map { it.toDouble() })
                series(up.map { it.toDouble() })
            }
        }
    }
    CartesianChartHost(
        chart = rememberCartesianChart(
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(
                    LineCartesianLayer.rememberLine(
                        fill = LineCartesianLayer.LineFill.single(fill(downColor)),
                        areaFill = LineCartesianLayer.AreaFill.single(
                            fill(
                                ShaderProvider.verticalGradient(
                                    listOf(
                                        downColor.copy(alpha = 0.38f),
                                        downColor.copy(alpha = 0.02f),
                                    )
                                )
                            )
                        ),
                        stroke = LineCartesianLayer.LineStroke.Continuous(2.5f),
                        pointConnector = LineCartesianLayer.PointConnector.cubic(),
                    ),
                    LineCartesianLayer.rememberLine(
                        fill = LineCartesianLayer.LineFill.single(fill(upColor)),
                        areaFill = LineCartesianLayer.AreaFill.single(
                            fill(
                                ShaderProvider.verticalGradient(
                                    listOf(
                                        upColor.copy(alpha = 0.34f),
                                        upColor.copy(alpha = 0.02f),
                                    )
                                )
                            )
                        ),
                        stroke = LineCartesianLayer.LineStroke.Continuous(2.5f),
                        pointConnector = LineCartesianLayer.PointConnector.cubic(),
                    ),
                )
            ),
            startAxis = null,
            bottomAxis = null,
        ),
        modelProducer = modelProducer,
        scrollState = rememberVicoScrollState(scrollEnabled = false),
        zoomState = rememberVicoZoomState(zoomEnabled = false),
        modifier = modifier,
    )
}

@Composable
fun SparklineVico(
    values: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val data = if (values.size >= 2) values else listOf(0f, 0f)
    val modelProducer = remember { CartesianChartModelProducer() }
    LaunchedEffect(data) {
        modelProducer.runTransaction {
            lineSeries { series(data.map { it.toDouble() }) }
        }
    }
    CartesianChartHost(
        chart = rememberCartesianChart(
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(
                    LineCartesianLayer.rememberLine(
                        fill = LineCartesianLayer.LineFill.single(
                            fill(color.copy(alpha = if (values.size >= 2) 1f else 0.35f))
                        ),
                        areaFill = LineCartesianLayer.AreaFill.single(
                            fill(
                                ShaderProvider.verticalGradient(
                                    listOf(
                                        color.copy(alpha = 0.32f),
                                        Color.Transparent,
                                    )
                                )
                            )
                        ),
                        stroke = LineCartesianLayer.LineStroke.Continuous(2f),
                        pointConnector = LineCartesianLayer.PointConnector.cubic(),
                    )
                )
            ),
            startAxis = null,
            bottomAxis = null,
        ),
        modelProducer = modelProducer,
        scrollState = rememberVicoScrollState(scrollEnabled = false),
        zoomState = rememberVicoZoomState(zoomEnabled = false),
        modifier = modifier,
    )
}

@Composable
fun BarChartVico(
    values: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val modelProducer = remember { CartesianChartModelProducer() }
    LaunchedEffect(values) {
        modelProducer.runTransaction {
            columnSeries { series(values.map { it.toDouble() }) }
        }
    }
    CartesianChartHost(
        chart = rememberCartesianChart(
            rememberColumnCartesianLayer(
                columnProvider = ColumnCartesianLayer.ColumnProvider.series(
                    rememberLineComponent(
                        fill = fill(
                            ShaderProvider.verticalGradient(
                                listOf(color, color.copy(alpha = 0.45f))
                            )
                        ),
                        thickness = 10.dp,
                    )
                )
            ),
            startAxis = null,
            bottomAxis = null,
        ),
        modelProducer = modelProducer,
        scrollState = rememberVicoScrollState(scrollEnabled = false),
        zoomState = rememberVicoZoomState(zoomEnabled = false),
        modifier = modifier,
    )
}
