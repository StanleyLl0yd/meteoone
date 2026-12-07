package com.sl.meteoone.forecast.data.dwd

import com.sl.meteoone.forecast.data.source.OfficialSourceRequest
import java.time.Instant

private const val MAX_GRID_FIELD_BYTES = 4L * 1024L * 1024L

private enum class DwdIconGridGeometryField(
    val fileToken: String,
) {
    LATITUDE("CLAT"),
    LONGITUDE("CLON"),
}

data class DwdIconGridGeometryPlan(
    val latitudeRequest: OfficialSourceRequest,
    val longitudeRequest: OfficialSourceRequest,
    val modelRun: Instant,
) {
    init {
        requireOperationalIconModelRun(modelRun)
        require(latitudeRequest == buildGridRequest(modelRun, DwdIconGridGeometryField.LATITUDE)) {
            "DWD ICON latitude geometry request must match the planned model run"
        }
        require(longitudeRequest == buildGridRequest(modelRun, DwdIconGridGeometryField.LONGITUDE)) {
            "DWD ICON longitude geometry request must match the planned model run"
        }
    }
}

object DwdIconGridGeometryPlanner {
    fun plan(modelRun: Instant): DwdIconGridGeometryPlan {
        requireOperationalIconModelRun(modelRun)

        return DwdIconGridGeometryPlan(
            latitudeRequest = buildGridRequest(modelRun, DwdIconGridGeometryField.LATITUDE),
            longitudeRequest = buildGridRequest(modelRun, DwdIconGridGeometryField.LONGITUDE),
            modelRun = modelRun,
        )
    }
}

private fun buildGridRequest(
    modelRun: Instant,
    field: DwdIconGridGeometryField,
): OfficialSourceRequest =
    dwdIconV1Request(modelRun, 0, field.fileToken, MAX_GRID_FIELD_BYTES)
