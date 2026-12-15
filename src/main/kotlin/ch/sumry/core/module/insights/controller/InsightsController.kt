package ch.sumry.core.module.insights.controller

import ch.sumry.core.module.insights.dto.DismissSubscriptionDTO
import ch.sumry.core.module.insights.dto.DismissedSubscriptionDTO
import ch.sumry.core.module.insights.dto.ForecastDTO
import ch.sumry.core.module.insights.dto.SubscriptionsDTO
import ch.sumry.core.module.insights.service.InsightsService
import jakarta.validation.Valid
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.security.Principal
import java.time.LocalDate
import java.util.*

@RestController
@RequestMapping("/api/insights")
class InsightsController(private val service: InsightsService) {

    private fun user(principal: Principal): UUID = UUID.fromString(principal.name)

    @GetMapping("/subscriptions")
    fun subscriptions(principal: Principal): SubscriptionsDTO = service.subscriptions(principal)

    /** "Not a subscription": 201 when newly dismissed, 200 when it already was. */
    @PostMapping("/subscriptions/dismissed")
    fun dismiss(@Valid @RequestBody dto: DismissSubscriptionDTO, principal: Principal): ResponseEntity<DismissedSubscriptionDTO> {
        val (dismissed, created) = service.dismiss(user(principal), dto.key)
        return ResponseEntity.status(if (created) HttpStatus.CREATED else HttpStatus.OK).body(dismissed)
    }

    /** Undo a dismissal: DELETE /api/insights/subscriptions/dismissed?key=avec */
    @DeleteMapping("/subscriptions/dismissed")
    fun undismiss(@RequestParam key: String, principal: Principal): ResponseEntity<Unit> {
        service.undismiss(user(principal), key)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/forecast")
    fun forecast(
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate?,
        principal: Principal,
    ): ForecastDTO = service.forecast(principal, date)
}
