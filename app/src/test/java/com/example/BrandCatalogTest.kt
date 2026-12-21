package com.example

import com.example.domain.model.AssetCategories
import com.example.domain.model.BrandCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrandCatalogTest {

    @Test
    fun allKeepwiseCategoriesHaveCuratedBrandsAndProducts() {
        val counts = BrandCatalog.categorySuggestionCounts()
        assertEquals(AssetCategories.PRESETS.size, counts.size)
        for (category in AssetCategories.PRESETS) {
            val (brands, items) = counts[category] ?: (0 to 0)
            assertTrue("Expected curated brands for $category", brands >= 10)
            assertTrue("Expected curated items for $category", items >= 10)
        }
    }

    @Test
    fun bangladeshiBrandsAndProductsResolveInExpectedCategories() {
        val foodNames = BrandCatalog.getNameSuggestions(
            query = "PRAN",
            category = "Food & Pantry",
            limit = 10
        )
        assertTrue(foodNames.contains("PRAN Mango Juice"))
        assertTrue(foodNames.contains("PRAN Chanachur"))

        val spiceNames = BrandCatalog.getNameSuggestions(
            query = "Radhuni",
            category = "Food & Pantry",
            limit = 10
        )
        assertTrue(spiceNames.contains("Radhuni Turmeric Powder"))

        assertTrue(
            BrandCatalog.getNameSuggestions("Teer", category = "Food & Pantry")
                .contains("Teer Soybean Oil")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Fresh Milk", category = "Food & Pantry")
                .contains("Fresh Milk Powder")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Igloo", category = "Food & Pantry")
                .contains("Igloo Ice Cream")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Meril Petroleum", category = "Cosmetics & Skincare")
                .contains("Meril Petroleum Jelly")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Savlon", category = "Personal Care")
                .contains("Savlon Antiseptic Cream")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Walton", category = "Electronics & Appliances")
                .contains("Walton Refrigerator")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Singer", category = "Electronics & Appliances")
                .contains("Singer Washing Machine")
        )
        assertTrue(
            BrandCatalog.getNameSuggestions("Hatil", category = "Home & Furniture")
                .contains("Hatil Bed")
        )
    }

    @Test
    fun bengaliAndPhoneticQueriesMatchRelevantBangladeshiItemsAndBrands() {
        val pranBnBrands = BrandCatalog.getBrandSuggestions(
            category = "Food & Pantry",
            query = "প্রাণ"
        )
        assertEquals("প্রাণ", pranBnBrands.firstOrNull())

        val pranBnItems = BrandCatalog.getNameSuggestions(
            query = "প্রাণ",
            category = "Food & Pantry"
        )
        assertTrue(pranBnItems.contains("প্রাণ আম জুস"))

        val turmericByBanglish = BrandCatalog.getNameSuggestions(
            query = "holud",
            category = "Food & Pantry"
        )
        assertTrue(turmericByBanglish.contains("Radhuni Turmeric Powder"))

        val frigateByBn = BrandCatalog.getNameSuggestions(
            query = "ফ্রিজ",
            category = "Electronics & Appliances"
        )
        assertTrue(frigateByBn.contains("ওয়ালটন রেফ্রিজারেটর"))

        // Additional Bengali brand & product searches across categories
        assertEquals("রাঁধুনি", BrandCatalog.getBrandSuggestions("Food & Pantry", "রাঁধুনি").firstOrNull())
        assertTrue(BrandCatalog.getNameSuggestions("হলুদ", category = "Food & Pantry").contains("রাঁধুনি হলুদ গুঁড়া"))
        assertTrue(BrandCatalog.getNameSuggestions("সয়াবিন", category = "Food & Pantry").contains("তীর সয়াবিন তেল"))
        assertEquals("স্কয়ার", BrandCatalog.getBrandSuggestions("Medicine & Health", "স্কয়ার").firstOrNull())
        assertTrue(BrandCatalog.getNameSuggestions("প্যারাসিটামল", category = "Medicine & Health").contains("নাপা প্যারাসিটামল"))
        assertEquals("ওয়ালটন", BrandCatalog.getBrandSuggestions("Electronics & Appliances", "ওয়ালটন").firstOrNull())
        assertEquals("হাতিল", BrandCatalog.getBrandSuggestions("Home & Furniture", "হাতিল").firstOrNull())
        assertTrue(BrandCatalog.getNameSuggestions("খাট", category = "Home & Furniture").contains("হাতিল খাট"))

        // Banglish / phonetic queries across pantry & care items
        assertTrue(BrandCatalog.getNameSuggestions("gura dudh", category = "Food & Pantry").contains("Fresh Milk Powder"))
        assertTrue(BrandCatalog.getNameSuggestions("sorishar tel", category = "Food & Pantry").contains("PRAN Mustard Oil"))
        assertTrue(BrandCatalog.getNameSuggestions("biskut", category = "Food & Pantry").contains("Olympic Energy Plus Biscuit"))
        assertTrue(BrandCatalog.getNameSuggestions("ঘরে তৈরি আমসত্ত্ব", category = "Food & Pantry").isEmpty())

        val medicineByBrandAlias = BrandCatalog.getNameSuggestions(
            query = "napa",
            category = "Medicine & Health"
        )
        assertTrue(medicineByBrandAlias.contains("Napa Paracetamol"))
    }

    @Test
    fun categoryPriorityAndRankingPreferExactAndActiveCategoryMatches() {
        val medicineSavlon = BrandCatalog.getNameSuggestions(
            query = "Savlon",
            category = "Medicine & Health",
            limit = 8
        )
        val personalSavlon = BrandCatalog.getNameSuggestions(
            query = "Savlon",
            category = "Personal Care",
            limit = 8
        )
        assertEquals("Savlon Antiseptic Liquid", medicineSavlon.first())
        assertTrue(personalSavlon.indexOf("Savlon Antiseptic Cream") < personalSavlon.indexOf("Savlon Antiseptic Liquid"))

        val foodMilk = BrandCatalog.getNameSuggestions(
            query = "Milk",
            previousNames = listOf("Fresh Milk Powder", "Milk"),
            category = "Food & Pantry",
            limit = 6
        )
        assertEquals("Milk", foodMilk.first())
    }

    @Test
    fun typoToleranceHelpsMinorSpellingMistakesWithoutPollutingCustomInput() {
        val typoBrand = BrandCatalog.getBrandSuggestions(
            category = "Electronics & Appliances",
            query = "Waltn"
        )
        assertTrue(typoBrand.contains("Walton"))

        val spiceTypo = BrandCatalog.getBrandSuggestions(
            category = "Food & Pantry",
            query = "Radhni"
        )
        assertTrue(spiceTypo.contains("Radhuni"))

        val customUnknown = BrandCatalog.getNameSuggestions(
            query = "CustomHomemadePickle99",
            category = "Food & Pantry"
        )
        assertTrue(customUnknown.isEmpty())
    }

    @Test
    fun suggestionsAreDeduplicatedAcrossHistoryAndCatalog() {
        val brands = BrandCatalog.getBrandSuggestions(
            category = "Electronics & Appliances",
            query = "walton",
            previousBrands = listOf("walton", "Walton", "WALTON"),
            limit = 10
        )
        assertEquals(1, brands.count { it.equals("walton", ignoreCase = true) })

        val names = BrandCatalog.getNameSuggestions(
            query = "Walton Refrigerator",
            previousNames = listOf("walton refrigerator", "Walton Refrigerator"),
            category = "Electronics & Appliances",
            limit = 10
        )
        assertEquals(1, names.count { it.equals("walton refrigerator", ignoreCase = true) })
        assertFalse(names.isEmpty())
    }

    @Test
    fun conciseGeneralItemsStayVisibleInTopSuggestionsAndCustomCategoriesStayDeduplicated() {
        val milkTop8 = BrandCatalog.getNameSuggestions(
            query = "Milk",
            previousNames = emptyList(),
            category = "Food & Pantry",
            limit = 8
        )
        assertEquals("Milk", milkTop8.first())
        assertTrue(
            "Expected concise 'Organic Milk' within default limit=8, got: $milkTop8",
            milkTop8.contains("Organic Milk")
        )

        val customCategoryBrands = BrandCatalog.getBrandSuggestions(
            category = "Gardening",
            query = "Dettol",
            limit = 10
        )
        assertEquals(1, customCategoryBrands.count { it.equals("Dettol", ignoreCase = true) })

        assertTrue(BrandCatalog.getBrandSuggestions("Food & Pantry", "   ").isEmpty())
        assertTrue(BrandCatalog.getNameSuggestions("PRAN", category = "Food & Pantry", limit = 0).isEmpty())
    }

    @Test
    fun structuredSuggestionsExposeAccurateProductBrandAndCategoryWithoutNaiveSplitting() {
        fun findExact(query: String, category: String = "") =
            BrandCatalog.getStructuredNameSuggestions(query = query, category = category, limit = 8)
                .first { it.displayLabel.equals(query, ignoreCase = true) }

        val pranJuice = findExact("PRAN Mango Juice", "Food & Pantry")
        assertEquals("Mango Juice", pranJuice.productName)
        assertEquals("PRAN", pranJuice.brandName)
        assertEquals("Food & Pantry", pranJuice.category)

        val pranFrooto = findExact("PRAN Frooto", "Food & Pantry")
        assertEquals("Frooto", pranFrooto.productName)
        assertEquals("PRAN", pranFrooto.brandName)
        assertEquals("Food & Pantry", pranFrooto.category)

        val turmeric = findExact("Radhuni Turmeric Powder", "Food & Pantry")
        assertEquals("Turmeric Powder", turmeric.productName)
        assertEquals("Radhuni", turmeric.brandName)
        assertEquals("Food & Pantry", turmeric.category)

        val fridge = findExact("Walton Refrigerator", "Electronics & Appliances")
        assertEquals("Refrigerator", fridge.productName)
        assertEquals("Walton", fridge.brandName)
        assertEquals("Electronics & Appliances", fridge.category)

        val napa = findExact("Napa Paracetamol", "Medicine & Health")
        assertEquals("Paracetamol", napa.productName)
        assertEquals("Napa", napa.brandName)
        assertEquals("Medicine & Health", napa.category)

        val savlon = findExact("Savlon Antiseptic Liquid", "Medicine & Health")
        assertEquals("Antiseptic Liquid", savlon.productName)
        assertEquals("Savlon", savlon.brandName)
        assertEquals("Medicine & Health", savlon.category)

        val hatilBed = findExact("Hatil Bed", "Home & Furniture")
        assertEquals("Bed", hatilBed.productName)
        assertEquals("Hatil", hatilBed.brandName)
        assertEquals("Home & Furniture", hatilBed.category)

        // Multiword brands must not split blindly at the first space
        val aciSalt = findExact("ACI Pure Salt", "Food & Pantry")
        assertEquals("Salt", aciSalt.productName)
        assertEquals("ACI Pure", aciSalt.brandName)

        val bombayCrackers = findExact("Bombay Sweets Potato Crackers", "Food & Pantry")
        assertEquals("Potato Crackers", bombayCrackers.productName)
        assertEquals("Bombay Sweets", bombayCrackers.brandName)

        val headShoulders = findExact("Head & Shoulders Shampoo", "Personal Care")
        assertEquals("Shampoo", headShoulders.productName)
        assertEquals("Head & Shoulders", headShoulders.brandName)

        // Bengali-script structured metadata preserves Bengali brand/product and canonical category
        val bnTurmeric = findExact("রাঁধুনি হলুদ গুঁড়া", "Food & Pantry")
        assertEquals("হলুদ গুঁড়া", bnTurmeric.productName)
        assertEquals("রাঁধুনি", bnTurmeric.brandName)
        assertEquals("Food & Pantry", bnTurmeric.category)

        val bnFridge = findExact("ওয়ালটন রেফ্রিজারেটর", "Electronics & Appliances")
        assertEquals("রেফ্রিজারেটর", bnFridge.productName)
        assertEquals("ওয়ালটন", bnFridge.brandName)
        assertEquals("Electronics & Appliances", bnFridge.category)

        // Banglish query still surfaces the structured catalog suggestion
        val banglishMatches = BrandCatalog.getStructuredNameSuggestions("holud", category = "Food & Pantry")
        val holudMatch = banglishMatches.first { it.displayLabel == "Radhuni Turmeric Powder" }
        assertEquals("Turmeric Powder", holudMatch.productName)
        assertEquals("Radhuni", holudMatch.brandName)
    }
}
