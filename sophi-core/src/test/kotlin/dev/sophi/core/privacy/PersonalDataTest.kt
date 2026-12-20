package dev.sophi.core.privacy

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun masked(text: String) = maskPersonalData(text) { type, _ -> "[PII:$type]" }

class PersonalDataTest : FunSpec({
    test("each type is found") {
        val cases = mapOf(
            "anna.petrova+work@mail.example.bg" to "email",
            "+359 888 123 456" to "phone",
            "+1 (555) 123-4567" to "phone",
            "+44 20 7946 0958" to "phone",
            "0049 30 1234567" to "phone",
            "0888 123 456" to "phone",
            "0888123456" to "phone",
            "(555) 123-4567" to "phone",
            "GB82 WEST 1234 5698 7654 32" to "iban",
            "DE89370400440532013000" to "iban",
            "BG80 BNBG 9661 1020 3456 78" to "iban",
            "4111 1111 1111 1111" to "card",
            "5500-0000-0000-0004" to "card",
            "378282246310005" to "card",
            "7501010010" to "national_id", // EGN, 1975-01-01
            "0041010002" to "national_id", // EGN, 2000-01-01 (month + 40)
            "12345678Z" to "national_id", // DNI
            "123-45-6789" to "national_id", // SSN
            "AB 12 34 56 C" to "national_id", // NINO
        )
        for ((raw, type) in cases) masked("see $raw here") shouldBe "see [PII:$type] here"
    }

    test("a sentence's full stop or comma after a phone is not part of it") {
        masked("Call 0888 123 456.") shouldBe "Call [PII:phone]."
        masked("Call +359 888 123 456, then mail.") shouldBe "Call [PII:phone], then mail."
        masked("Call (555) 123-4567.") shouldBe "Call [PII:phone]."
    }

    test("checksums: a near miss is left alone") {
        masked("GB82 WEST 1234 5698 7654 33") shouldNotContain "PII" // IBAN mod 97 fails
        masked("4111111111111112") shouldNotContain "PII" // Luhn fails
        masked("7501010011") shouldNotContain "PII" // EGN checksum fails
        masked("8513456789") shouldNotContain "PII" // EGN month 13
        masked("12345678A") shouldNotContain "PII" // DNI letter wrong
        masked("666-45-6789") shouldNotContain "PII" // SSN area 666
    }

    test("false positives: quantities, dates, times, order numbers, versions, addresses") {
        val plain = listOf(
            "1,250 kg", "3.5 liters", "100000 units", "0.0001", "Room 0101", "between 2020-2024",
            "2026-12-20", "20.12.2026", "01.02.2026", "12/20/2026", "05-12-2026 10:30", "at 10:30",
            "ORD-2024-001234", "order 112-3456789-1234567", "#1234567890", "invoice 1234567890123456",
            "192.168.0.121", "v1.12.3", "version 2.0.1", "npm i left-pad@1.3.0", "@types/node", "user@localhost",
            "+5 units", "+20.5%", "#0012345678", "ISBN 978-3-16-148410-0", "SKU 4006381333931",
        )
        for (text in plain) masked(text) shouldBe text
    }

    test("several in one text, all masked") {
        val out = masked("Mail a@b.io or call +359 888 123 456; pay to DE89 3704 0044 0532 0130 00.")
        out shouldBe "Mail [PII:email] or call [PII:phone]; pay to [PII:iban]."
    }

    test("maskPersonalJson masks string values and keeps the JSON valid") {
        val json = """{"to":"line1\nanna@example.com","n":3,"note":"call 0888 123 456"}"""
        val out = maskPersonalJson(json) { type, _ -> "[PII:$type]" }
        val o = Json.parseToJsonElement(out).jsonObject
        o["to"]!!.jsonPrimitive.content shouldBe "line1\n[PII:email]"
        o["note"]!!.jsonPrimitive.content shouldBe "call [PII:phone]"
        out shouldContain "\"n\":3"
        maskPersonalJson("not json a@b.io") { type, _ -> "[PII:$type]" } shouldBe "not json [PII:email]"
    }

    test("an escape in raw JSON text is not part of the value next to it") {
        val seen = mutableListOf<String>()
        val raw = """{"to":"line1\nanna@example.com","p":"x\t+359 888 123 456","i":"\rDE89370400440532013000","q":"\"a@b.io\""}"""
        val out = maskPersonalData(raw) { type, value -> seen += value; "[PII:$type]" }
        out shouldBe """{"to":"line1\n[PII:email]","p":"x\t[PII:phone]","i":"\r[PII:iban]","q":"\"[PII:email]\""}"""
        seen shouldBe listOf("anna@example.com", "+359 888 123 456", "DE89370400440532013000", "a@b.io")
    }
})
