package com.topsort.analytics.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

/**
 * The events API rejects a whole purchase with a 400 when any item breaks these rules, so the SDK
 * has to sort the items before the purchase is cached: bad items are left out, gifts at 0 are left
 * out, and the rest is sent.
 */
internal class PurchaseValidationTest {

    private val valid = PurchasedItem(productId = "p1", quantity = 1, unitPrice = 25)

    @Test
    fun `valid items are all sendable`() {
        val checked = checkPurchaseItems(listOf(valid, valid.copy(quantity = 3)))

        assertThat(checked.sendable).containsExactly(valid, valid.copy(quantity = 3))
        assertThat(checked.gifts).isEmpty()
        assertThat(checked.invalidCount).isZero()
        assertThat(checked.errors).isEmpty()
    }

    @Test
    fun `an empty item list has nothing to send and no errors`() {
        val checked = checkPurchaseItems(emptyList())

        assertThat(checked.sendable).isEmpty()
        assertThat(checked.invalidCount).isZero()
        assertThat(checked.errors).isEmpty()
    }

    @Test
    fun `a gift at zero unitPrice is set apart, not invalid`() {
        val gift = valid.copy(productId = "gift", unitPrice = 0)
        val checked = checkPurchaseItems(listOf(valid, gift))

        assertThat(checked.sendable).containsExactly(valid)
        assertThat(checked.gifts).containsExactly(gift)
        assertThat(checked.invalidCount).isZero()
    }

    @Test
    fun `missing unitPrice is invalid`() {
        val checked = checkPurchaseItems(listOf(valid.copy(unitPrice = null)))

        assertThat(checked.sendable).isEmpty()
        assertThat(checked.invalidCount).isEqualTo(1)
        assertThat(checked.errors).containsExactly("items[0] (p1): unitPrice is required")
    }

    @Test
    fun `negative unitPrice is invalid`() {
        assertThat(checkPurchaseItems(listOf(valid.copy(unitPrice = -5))).errors)
            .containsExactly("items[0] (p1): unitPrice must not be negative, was -5")
    }

    @Test
    fun `zero quantity is invalid`() {
        assertThat(checkPurchaseItems(listOf(valid.copy(quantity = 0))).errors)
            .containsExactly("items[0] (p1): quantity must be at least 1, was 0")
    }

    @Test
    fun `negative quantity is invalid`() {
        assertThat(checkPurchaseItems(listOf(valid.copy(quantity = -2))).errors)
            .containsExactly("items[0] (p1): quantity must be at least 1, was -2")
    }

    @Test
    fun `empty productId is invalid`() {
        assertThat(checkPurchaseItems(listOf(valid.copy(productId = ""))).errors)
            .containsExactly("items[0] (): productId must not be blank")
    }

    @Test
    fun `whitespace-only productId is invalid`() {
        val checked = checkPurchaseItems(listOf(valid, valid.copy(productId = "  ")))

        assertThat(checked.sendable).containsExactly(valid)
        assertThat(checked.invalidCount).isEqualTo(1)
        assertThat(checked.errors).containsExactly("items[1] (  ): productId must not be blank")
    }

    @Test
    fun `a gift that breaks a rule counts as invalid, not as a gift`() {
        val checked = checkPurchaseItems(listOf(valid, valid.copy(productId = "gift", quantity = 0, unitPrice = 0)))

        assertThat(checked.gifts).isEmpty()
        assertThat(checked.invalidCount).isEqualTo(1)
        assertThat(checked.errors).containsExactly("items[1] (gift): quantity must be at least 1, was 0")
    }

    @Test
    fun `invalid items are left out and the rest is sendable, with every broken field reported`() {
        val checked = checkPurchaseItems(
            listOf(
                valid,
                valid.copy(productId = "p2", quantity = 0, unitPrice = null),
                valid.copy(productId = "p3", unitPrice = -1),
                valid.copy(productId = "p4"),
            )
        )

        assertThat(checked.sendable.map { it.productId }).containsExactly("p1", "p4")
        assertThat(checked.invalidCount).isEqualTo(2)
        assertThat(checked.errors).containsExactly(
            "items[1] (p2): quantity must be at least 1, was 0",
            "items[1] (p2): unitPrice is required",
            "items[2] (p3): unitPrice must not be negative, was -1",
        )
    }
}
