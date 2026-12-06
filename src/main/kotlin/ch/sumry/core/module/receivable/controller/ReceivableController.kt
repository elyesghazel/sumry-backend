package ch.sumry.core.module.receivable.controller

import ch.sumry.core.module.receivable.dto.*
import ch.sumry.core.module.receivable.service.ReceivableBookingService
import ch.sumry.core.module.receivable.service.ReceivableService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.security.Principal
import java.util.*

@RestController
@RequestMapping("/api/receivables")
class ReceivableController(
    private val service: ReceivableService,
    private val booking: ReceivableBookingService,
) {

    private fun user(principal: Principal): UUID = UUID.fromString(principal.name)

    /** GET /api/receivables?status=open|settled|all (default open). */
    @GetMapping
    fun list(@RequestParam(required = false) status: String?, principal: Principal): ReceivableListDTO =
        service.list(user(principal), status)

    @PostMapping
    fun create(@RequestBody dto: ReceivableCreateDTO, principal: Principal): ResponseEntity<ReceivableDTO> =
        ResponseEntity.status(HttpStatus.CREATED)
            .body(service.create(user(principal), dto.transactionId, dto.person, dto.amount, dto.share, dto.note))

    @PutMapping("/{id}")
    fun update(@PathVariable id: UUID, @RequestBody dto: ReceivableUpdateDTO, principal: Principal): ReceivableDTO =
        service.update(user(principal), id, dto)

    @DeleteMapping("/{id}")
    fun delete(@PathVariable id: UUID, principal: Principal): ResponseEntity<Unit> {
        service.delete(user(principal), id)
        return ResponseEntity.noContent().build()
    }

    /** Returns the receivables the payback touched. With a deposit, books the money first. */
    @PostMapping("/settle")
    fun settle(@RequestBody dto: SettleDTO, principal: Principal): List<ReceivableDTO> = booking.settle(user(principal), dto)

    @DeleteMapping("/settlements/{id}")
    fun deleteSettlement(@PathVariable id: UUID, principal: Principal): ResponseEntity<Unit> {
        booking.deleteSettlement(user(principal), id)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/suggestions")
    fun suggestions(@RequestParam(defaultValue = "45") days: Int, principal: Principal): List<ReceivableSuggestionDTO> =
        service.suggestions(user(principal), days)

    @GetMapping("/people")
    fun people(principal: Principal): List<PersonAliasesDTO> = service.people(user(principal))

    @PutMapping("/people/{person}")
    fun setAliases(@PathVariable person: String, @RequestBody dto: PersonAliasesUpdateDTO, principal: Principal): PersonAliasesDTO =
        service.setAliases(user(principal), person, dto.aliases)

    // ------------------------------------------------------------------- rules

    @GetMapping("/rules")
    fun rules(principal: Principal): List<ReceivableRuleDTO> = service.listRules(user(principal))

    @PostMapping("/rules")
    fun createRule(@RequestBody dto: ReceivableRuleCreateDTO, principal: Principal): ResponseEntity<ReceivableRuleDTO> =
        ResponseEntity.status(HttpStatus.CREATED).body(service.createRule(user(principal), dto))

    @PutMapping("/rules/{id}")
    fun updateRule(@PathVariable id: UUID, @RequestBody dto: ReceivableRuleUpdateDTO, principal: Principal): ReceivableRuleDTO =
        service.updateRule(user(principal), id, dto)

    @DeleteMapping("/rules/{id}")
    fun deleteRule(@PathVariable id: UUID, principal: Principal): ResponseEntity<Unit> {
        service.deleteRule(user(principal), id)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/rules/test")
    fun testRule(@RequestParam description: String, principal: Principal): ReceivableRuleTestDTO =
        service.testRule(user(principal), description)
}
