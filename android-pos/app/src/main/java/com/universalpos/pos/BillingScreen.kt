package com.universalpos.pos

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
fun DietDot(diet: String) {
    val color = when (diet) {
        "egg" -> BmColors.Egg
        "nonveg" -> BmColors.NonVeg
        "drink" -> BmColors.Info
        "sweet" -> Color(0xFFE879A8)
        "other" -> BmColors.Gold
        else -> BmColors.Veg
    }
    Box(
        modifier = Modifier
            .size(13.dp)
            .border(1.3.dp, color, RoundedCornerShape(3.dp)),
        contentAlignment = Alignment.Center
    ) {
        Box(modifier = Modifier.size(6.dp).background(color, CircleShape))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BillingScreen(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    val curSpaceId by vm.curSpaceId.collectAsState()
    val curOrderId by vm.curOrderId.collectAsState()
    val curOrderStatus by vm.curOrderStatus.collectAsState()
    val curPaymentStatus by vm.curPaymentStatus.collectAsState()
    val curOrderToken by vm.curOrderToken.collectAsState()
    val curOrderCreatedMs by vm.curOrderCreatedMs.collectAsState()
    val linkedSpaceIds by vm.curLinkedSpaceIds.collectAsState()
    val draftItems by vm.draftItems.collectAsState()
    val custName by vm.custName.collectAsState()
    val custPhone by vm.custPhone.collectAsState()
    val discVal by vm.discVal.collectAsState()
    val discType by vm.discType.collectAsState()
    val applyGst by vm.applyGst.collectAsState()
    val scrollSignal by vm.scrollToPhoneSignal.collectAsState()
    val staffName by vm.staffName.collectAsState()
    val curOrderStaffName by vm.curOrderStaffName.collectAsState()

    var search by remember { mutableStateOf("") }
    var selectedCat by remember { mutableStateOf("NONE") } // Default "None" keeps Bill screen clean & uncluttered!
    var selectedDiet by remember { mutableStateOf("all") }
    var showMoveDlg by remember { mutableStateOf(false) }
    var showCustomDrink by remember { mutableStateOf(false) }
    var showCancelConfirm by remember { mutableStateOf(false) }
    var manualQtyTarget by remember { mutableStateOf<Triple<String, Int, (Int) -> Unit>?>(null) }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val space = db.spaces.firstOrNull { it.id == curSpaceId }
    val bevCatIds = remember(db.categories) {
        db.categories.filter { it.id == "cat-beverages" || it.group.contains("beverage", ignoreCase = true) }.map { it.id }.toSet()
    }
    val dietMatched = remember(db.menuItems, selectedDiet, bevCatIds) {
        db.menuItems.filter { m ->
            when (selectedDiet) {
                "all" -> true
                "beverage" -> m.categoryId in bevCatIds || m.diet == "drink"
                "chinese" -> {
                    val sub = m.subCategory.lowercase()
                    val nm = m.name.lowercase()
                    sub == "chinese" || sub == "chowmin" || sub == "combos" ||
                        nm.contains("chowmin") || nm.contains("noodle") || nm.contains("combo") ||
                        nm.contains("munchurian") || nm.contains("manchurian") || nm.contains("chilli")
                }
                else -> m.diet == selectedDiet
            }
        }
    }
    val selectedMenuIds = remember(draftItems) {
        draftItems.asSequence().filter { it.quantity > 0 }.map { it.menuItemId }.toSet()
    }
    val filteredItems = remember(dietMatched, search, selectedCat, selectedMenuIds) {
        val q = search.trim().lowercase()
        if (q.isEmpty() && selectedCat == "NONE") {
            emptyList()
        } else {
            val catNames = db.categories.associateBy({ it.id }, { it.name.lowercase() })
            dietMatched.filter { m ->
                (q.isNotEmpty() || selectedCat == "ALL" || selectedCat == "SHOW_MORE" || m.categoryId == selectedCat) &&
                    (q.isEmpty() || m.name.lowercase().contains(q) || (catNames[m.categoryId] ?: "").contains(q) || m.subCategory.lowercase().contains(q))
            }.sortedByDescending { it.id in selectedMenuIds }
        }
    }

    val totals = vm.currentTotals()
    val totalQty = draftItems.sumOf { it.quantity }
    val unsentQty = draftItems.sumOf { (it.quantity - it.sentToKitchenQty).coerceAtLeast(0) }
    val isRunning = curOrderId != null && curOrderStatus == "running"
    val areaLabel = vm.currentAreaLabel()
    val summaryItemIndex = 2 + (if (filteredItems.isEmpty() && search.isBlank() && selectedCat == "NONE") 1 else filteredItems.size)

    LaunchedEffect(scrollSignal) {
        if (scrollSignal > 0) listState.animateScrollToItem(summaryItemIndex)
    }

    Box(modifier = Modifier.fillMaxSize().background(BmColors.BgDeep)) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 92.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Item 0: Active Seat Header + Quick Cabin Fee / Drink / Clear / Move
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                    border = BorderStroke(1.dp, if (linkedSpaceIds.size >= 2) BmColors.Info else BmColors.GoldBorderStrong),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isRunning) {
                            Surface(color = Color(0x30FF9138), shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, Color(0xFFFF9C42))) {
                                Text(
                                    "● RUNNING BILL ${if (curOrderToken > 0) "#$curOrderToken" else ""} · ${IstTime.elapsed(curOrderCreatedMs)}" + if (unsentQty > 0) " · $unsentQty new to add" else "",
                                    color = Color(0xFFFFCA8A), fontSize = 10.sp, fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                        if (linkedSpaceIds.size >= 2) {
                            Surface(color = Color(0x2850A5F1), shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, BmColors.Info.copy(0.6f))) {
                                Text(
                                    "BIG GROUP MERGED (${linkedSpaceIds.size} TABLES) — Settles all together",
                                    color = BmColors.Info, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    areaLabel,
                                    color = BmColors.Gold,
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 20.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "$totalQty item(s) · ${BillingCalc.inr(totals.grandTotal)} · ${curOrderStaffName.ifBlank { staffName }}",
                                    color = BmColors.TextSecondary,
                                    fontSize = 11.5.sp
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                OutlinedButton(
                                    onClick = { scope.launch { listState.animateScrollToItem(summaryItemIndex) } },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    border = BorderStroke(1.dp, BmColors.Gold)
                                ) { Text("↓ Bill", color = BmColors.Gold, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                                if (linkedSpaceIds.size < 2) {
                                    OutlinedButton(
                                        onClick = { showMoveDlg = true },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        border = BorderStroke(1.dp, if (space?.type == "parcel") BmColors.Info else BmColors.GoldBorder)
                                    ) {
                                        Text(
                                            if (space?.type == "parcel") "Move → Table" else "Move",
                                            color = if (space?.type == "parcel") BmColors.Info else BmColors.TextPrimary,
                                            fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = { showCancelConfirm = true },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    border = BorderStroke(1.dp, BmColors.Danger.copy(alpha = 0.7f))
                                ) { Text("Cancel", color = BmColors.Danger, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                            }
                        }

                        if (space?.type == "cabin") {
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text("Cabin Fee:", color = BmColors.Gold, fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterVertically))
                                listOf(0.5 to "30m", 1.0 to "1h", 1.5 to "1.5h", 2.0 to "2h", 3.0 to "3h").forEach { (h, lbl) ->
                                    val amt = (db.settings.cabinHourlyRate * h).toInt()
                                    Surface(
                                        color = BmColors.GoldSoft,
                                        shape = RoundedCornerShape(6.dp),
                                        border = BorderStroke(1.dp, BmColors.GoldBorder),
                                        modifier = Modifier.clickable { vm.addCabinFeeLine(h) }
                                    ) {
                                        Text("$lbl ₹$amt", color = BmColors.GoldBright, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                    }
                                }
                            }
                        }

                        if (space?.type == "parcel") {
                            val isPaidParcel = curPaymentStatus == "paid"
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Parcel:", color = BmColors.Info, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Surface(
                                    color = if (isPaidParcel) BmColors.Ok else BmColors.BgDeep,
                                    border = BorderStroke(1.2.dp, if (isPaidParcel) BmColors.Ok else BmColors.GoldBorder),
                                    shape = RoundedCornerShape(7.dp),
                                    modifier = Modifier.weight(1f).clickable { vm.setDraftPaymentStatus("paid") }
                                ) {
                                    Text(
                                        "✓ Paid Parcel",
                                        color = if (isPaidParcel) BmColors.TextDark else BmColors.Ok,
                                        fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold,
                                        textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp)
                                    )
                                }
                                Surface(
                                    color = if (!isPaidParcel) BmColors.Warn else BmColors.BgDeep,
                                    border = BorderStroke(1.2.dp, if (!isPaidParcel) BmColors.Warn else BmColors.GoldBorder),
                                    shape = RoundedCornerShape(7.dp),
                                    modifier = Modifier.weight(1f).clickable { vm.setDraftPaymentStatus("cod") }
                                ) {
                                    Text(
                                        "Pay on Delivery",
                                        color = if (!isPaidParcel) BmColors.TextDark else BmColors.Warn,
                                        fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold,
                                        textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp)
                                    )
                                }
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                OutlinedTextField(
                                    value = custName,
                                    onValueChange = { vm.setCustName(it) },
                                    label = { Text("Customer Name", fontSize = 10.5.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    colors = bmFieldColors()
                                )
                                OutlinedTextField(
                                    value = custPhone,
                                    onValueChange = { vm.setCustPhone(it) },
                                    label = { Text("Mobile No.", fontSize = 10.5.sp) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    colors = bmFieldColors()
                                )
                            }
                        }
                    }
                }
            }

            // Item 1: Search + Quick Custom Drink Button + Diet + Category Chips
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = search,
                            onValueChange = { search = it },
                            placeholder = { Text("Search dishes, drinks…", color = BmColors.TextMuted, fontSize = 13.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = bmFieldColors(),
                            shape = RoundedCornerShape(8.dp)
                        )
                        Button(
                            onClick = { showCustomDrink = true },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Info, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp),
                            shape = RoundedCornerShape(8.dp)
                        ) { Text("+ Drink", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold) }
                    }
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val dietOptions = listOf(
                            "all" to "All",
                            "veg" to "Veg",
                            "nonveg" to "Non-Veg",
                            "egg" to "Egg",
                            "beverage" to "Beverage",
                            "chinese" to "Chinese"
                        )
                        dietOptions.forEach { (k, lbl) ->
                            val active = selectedDiet == k
                            FilterChip(
                                selected = active,
                                onClick = { selectedDiet = k },
                                label = { Text(lbl, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = BmColors.Gold,
                                    selectedLabelColor = BmColors.TextDark,
                                    containerColor = BmColors.BgCard,
                                    labelColor = BmColors.TextSecondary
                                )
                            )
                        }
                    }
                    // "None" FIRST (default — keeps screen uncluttered!), then 12 generic categories, then "Show More" STRICTLY LAST
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val noneOn = selectedCat == "NONE" && search.isBlank()
                        Surface(
                            color = if (noneOn) BmColors.Gold else BmColors.BgCard,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, if (noneOn) BmColors.Gold else BmColors.GoldBorderStrong),
                            modifier = Modifier.clickable {
                                selectedCat = "NONE"
                            }
                        ) {
                            Text(
                                "None",
                                color = if (noneOn) BmColors.TextDark else BmColors.GoldBright,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                        val allOn = selectedCat == "ALL"
                        Surface(
                            color = if (allOn) BmColors.Gold else BmColors.BgCard,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, if (allOn) BmColors.Gold else BmColors.GoldBorderStrong),
                            modifier = Modifier.clickable { selectedCat = "ALL" }
                        ) {
                            Text(
                                "All (${dietMatched.size})",
                                color = if (allOn) BmColors.TextDark else BmColors.GoldBright,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                        db.categories.forEach { c ->
                            val cnt = dietMatched.count { it.categoryId == c.id }
                            val active = selectedCat == c.id
                            Surface(
                                color = if (active) BmColors.Gold else BmColors.BgCard,
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, if (active) BmColors.Gold else BmColors.GoldBorder),
                                modifier = Modifier.clickable {
                                    selectedCat = c.id
                                }
                            ) {
                                Text(
                                    "${c.name} ($cnt)",
                                    color = if (active) BmColors.TextDark else BmColors.TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                        val moreOn = selectedCat == "SHOW_MORE"
                        Surface(
                            color = if (moreOn) Color(0x3050A5F1) else BmColors.BgCard,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(if (moreOn) 1.5.dp else 1.dp, BmColors.Info),
                            modifier = Modifier.clickable {
                                selectedCat = "SHOW_MORE"
                            }
                        ) {
                            Text(
                                "Show More (${dietMatched.size})",
                                color = if (moreOn) Color(0xFFBFE0FF) else BmColors.Info,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.ExtraBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            // Empty prompt when "None" is selected so Bill screen starts clean & uncluttered
            if (filteredItems.isEmpty() && search.isBlank() && selectedCat == "NONE") {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                        border = BorderStroke(1.dp, BmColors.GoldBorder),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(18.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Menu hidden (None selected)", color = BmColors.Gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text("Tap a category above, search a dish, or tap Show More.", color = BmColors.TextSecondary, fontSize = 11.5.sp, textAlign = TextAlign.Center)
                        }
                    }
                }
            }

            // Menu Item Cards with Inline Quantity Stepper right where price is displayed
            items(filteredItems, key = { it.id }) { m ->
                val anySelected = draftItems.any { it.menuItemId == m.id && it.quantity > 0 }
                Card(
                    colors = CardDefaults.cardColors(containerColor = if (anySelected) BmColors.BgCardSelected else BmColors.BgCard),
                    border = BorderStroke(if (anySelected) 1.5.dp else 1.dp, if (anySelected) BmColors.Gold else BmColors.GoldBorder),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            DietDot(m.diet)
                            Text(
                                m.name + if (!m.available) " (Sold Out)" else "",
                                color = if (m.available) BmColors.TextPrimary else BmColors.TextMuted,
                                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        // Webpage-style horizontal variant rows: [Variant / ₹Price]   [+ ADD] or [− | qty | +]
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            m.variants.forEach { v ->
                                val line = draftItems.firstOrNull {
                                    it.menuItemId == m.id && it.variantLabel == v.label && it.unitPrice == v.price
                                }
                                val qty = line?.quantity ?: 0
                                val hasQty = qty > 0

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 44.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (hasQty) Color(0x1EE4C590) else BmColors.BgDeep)
                                        .border(
                                            width = if (hasQty) 1.3.dp else 1.dp,
                                            color = if (hasQty) BmColors.Gold else BmColors.GoldBorder,
                                            shape = RoundedCornerShape(9.dp)
                                        )
                                        .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                        if (v.label != "Regular" && v.label.isNotBlank()) {
                                            Text(
                                                v.label,
                                                color = BmColors.TextSecondary,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Text(
                                            BillingCalc.inr(v.price),
                                            color = if (m.available) BmColors.GoldBright else BmColors.TextMuted,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            maxLines = 1
                                        )
                                    }

                                    if (hasQty) {
                                        Row(
                                            modifier = Modifier
                                                .height(34.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(BmColors.Gold),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                Modifier.width(34.dp).fillMaxHeight().clickable { vm.adjustItemVariant(m, v, -1) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text("−", color = BmColors.TextDark, fontSize = 19.sp, fontWeight = FontWeight.Black)
                                            }
                                            Box(
                                                Modifier
                                                    .defaultMinSize(minWidth = 30.dp)
                                                    .fillMaxHeight()
                                                    .clickable {
                                                        val vTag = if (v.label.isNotBlank() && v.label != "Regular") " (${v.label})" else ""
                                                        manualQtyTarget = Triple("${m.name}$vTag", qty) { newQ ->
                                                            vm.setItemVariantQty(m, v, newQ)
                                                        }
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    qty.toString(),
                                                    color = BmColors.TextDark,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.Black,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.padding(horizontal = 4.dp),
                                                    maxLines = 1
                                                )
                                            }
                                            Box(
                                                Modifier.width(34.dp).fillMaxHeight().clickable { vm.adjustItemVariant(m, v, +1) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text("+", color = BmColors.TextDark, fontSize = 19.sp, fontWeight = FontWeight.Black)
                                            }
                                        }
                                    } else {
                                        Surface(
                                            color = BmColors.GoldSoft,
                                            shape = RoundedCornerShape(8.dp),
                                            border = BorderStroke(1.dp, if (m.available) BmColors.Gold else BmColors.GoldBorder),
                                            modifier = Modifier
                                                .height(34.dp)
                                                .defaultMinSize(minWidth = 68.dp)
                                                .clickable(enabled = m.available) { vm.adjustItemVariant(m, v, +1) }
                                        ) {
                                            Box(
                                                Modifier.padding(horizontal = 12.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    "+ ADD",
                                                    color = if (m.available) BmColors.GoldBright else BmColors.TextMuted,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Final Item: Customer Details + Cart Summary + Clean Action Buttons (NO Print QR, NO Prepaid Token)
            item {
                Spacer(Modifier.height(6.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                    border = BorderStroke(1.4.dp, BmColors.GoldBorderStrong),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Customer Details & Final Bill", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)

                        OutlinedTextField(
                            value = custPhone,
                            onValueChange = { vm.setCustPhone(it) },
                            label = { Text("Mobile Number (Optional)") },
                            placeholder = { Text("Phone number (optional)", color = BmColors.TextMuted) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            colors = bmFieldColors()
                        )

                        OutlinedTextField(
                            value = custName,
                            onValueChange = { vm.setCustName(it) },
                            label = { Text("Guest / Group Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            colors = bmFieldColors()
                        )

                        HorizontalDivider(color = BmColors.GoldBorder)

                        if (draftItems.isEmpty()) {
                            Text("No items selected yet.", color = BmColors.TextMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
                        } else {
                            draftItems.forEach { line ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Surface(
                                                color = BmColors.GoldSoft,
                                                border = BorderStroke(1.dp, BmColors.GoldBorderStrong),
                                                shape = RoundedCornerShape(5.dp),
                                                modifier = Modifier.clickable {
                                                    manualQtyTarget = Triple(line.name, line.quantity) { newQ ->
                                                        vm.setLineItemQty(line.lineId, newQ)
                                                    }
                                                }
                                            ) {
                                                Text(
                                                    "${line.quantity}×",
                                                    color = BmColors.GoldBright, fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                            Text(
                                                line.name + if (line.variantLabel != "Regular") " (${line.variantLabel})" else "",
                                                color = BmColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (line.sentToKitchenQty < line.quantity && line.menuItemId != "cabin-fee") {
                                            Text("NEW ${line.quantity - line.sentToKitchenQty} (unsent KOT)", color = BmColors.Warn, fontSize = 10.sp)
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(BillingCalc.inr(line.unitPrice * line.quantity), color = BmColors.GoldBright, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                        Surface(
                                            color = BmColors.BgDeep,
                                            border = BorderStroke(1.dp, BmColors.Danger.copy(alpha = 0.75f)),
                                            shape = RoundedCornerShape(6.dp),
                                            modifier = Modifier
                                                .size(30.dp)
                                                .clickable { vm.setLineItemQty(line.lineId, line.quantity - 1) }
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text("−", color = BmColors.Danger, fontSize = 18.sp, fontWeight = FontWeight.Black)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = BmColors.GoldBorder)

                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = discVal, onValueChange = { vm.setDiscVal(it) },
                                label = { Text("Disc") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true, modifier = Modifier.width(90.dp), colors = bmFieldColors()
                            )
                            Surface(
                                color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.clickable { vm.setDiscType(if (discType == "flat") "percent" else "flat") }
                            ) {
                                Text(if (discType == "flat") "₹" else "%", color = BmColors.Gold, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
                            }
                            Spacer(Modifier.weight(1f))
                            Surface(
                                color = if (applyGst) BmColors.GoldSoft else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (applyGst) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.clickable { vm.setApplyGst(!applyGst) }
                            ) {
                                Text(
                                    if (applyGst) "GST ON (${(db.settings.cgstPercent + db.settings.sgstPercent).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }}%)" else "GST OFF (0%)",
                                    color = if (applyGst) BmColors.GoldBright else BmColors.TextSecondary,
                                    fontSize = 11.5.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp)
                                )
                            }
                        }

                        SumLine("Subtotal", BillingCalc.inr(totals.subtotal, true))
                        if (totals.discountAmount > 0) SumLine("Discount", "-${BillingCalc.inr(totals.discountAmount, true)}")
                        if (applyGst) SumLine("CGST + SGST", BillingCalc.inr(totals.cgstAmount + totals.sgstAmount, true))
                        if (kotlin.math.abs(totals.roundOff) >= 0.01) SumLine("Round Off", "${if (totals.roundOff >= 0) "+" else ""}${BillingCalc.inr(totals.roundOff, true)}")

                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("GRAND TOTAL", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 22.sp)
                            Text(BillingCalc.inr(totals.grandTotal), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        }

                        // Action Buttons (NO Print QR, NO Prepaid Token on Billing)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.saveCurrentOrder() }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                                Text("Save Order", color = BmColors.TextPrimary, fontSize = 11.5.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(onClick = { vm.printKot() }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp), border = BorderStroke(1.dp, BmColors.Gold)) {
                                Text("Print KOT", color = BmColors.Gold, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.printEstimate() }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                                Text("Print Bill", color = BmColors.TextPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(onClick = { vm.previewCurrentBill() }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                                Text("58mm Preview", color = BmColors.TextSecondary, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { vm.openCurrentBillQrOnScreen() },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2B6CB0), contentColor = Color.White)
                            ) { Text("Show QR", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                            OutlinedButton(
                                onClick = { vm.printEstimateWithQr() },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                                border = BorderStroke(1.dp, BmColors.Gold)
                            ) { Text("Print Bill + QR", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        }

                        OutlinedButton(
                            onClick = { vm.startOrAddRunningBill() },
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0x28FF9138)),
                            border = BorderStroke(1.4.dp, Color(0xFFFF9C42))
                        ) {
                            Text(
                                if (isRunning) {
                                    if (unsentQty > 0) "● Add $unsentQty New as (Running) (${BillingCalc.inr(totals.grandTotal)})"
                                    else "● Save as (Running) (${BillingCalc.inr(totals.grandTotal)})"
                                } else {
                                    "● Add as (Running) (${BillingCalc.inr(totals.grandTotal)})"
                                },
                                color = Color(0xFFFFCA8A), fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp,
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            "Adds items directly as (Running) — no KOT print required.",
                            color = BmColors.TextMuted, fontSize = 10.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                        )

                        Button(
                            onClick = { vm.openSettleDialog() },
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                        ) {
                            Text("SETTLE BILL (${BillingCalc.inr(totals.grandTotal)})", fontWeight = FontWeight.ExtraBold, fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        if (curOrderId != null || draftItems.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { showCancelConfirm = true },
                                modifier = Modifier.fillMaxWidth().height(42.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                border = BorderStroke(1.2.dp, BmColors.Danger)
                            ) {
                                Text("✕ Cancel Order", color = BmColors.Danger, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Text(
                            "Inside Settle you can choose Cash / UPI / Card / Split, GST ON/OFF, and Settle (No Print) or Settle & Print.",
                            color = BmColors.TextMuted, fontSize = 10.5.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        if (showCancelConfirm) {
            AlertDialog(
                onDismissRequest = { showCancelConfirm = false },
                containerColor = BmColors.BgCard,
                title = { Text("Cancel Order?", color = BmColors.Danger, fontFamily = FontFamily.Serif) },
                text = { Text("Cancel and remove this order for $areaLabel? It will stay deleted across PC & synced phones.", color = BmColors.TextPrimary, fontSize = 13.sp) },
                confirmButton = {
                    Button(
                        onClick = { showCancelConfirm = false; vm.clearCurrentOrder() },
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Danger, contentColor = Color.White)
                    ) { Text("Yes, Cancel Order", fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { showCancelConfirm = false }) { Text("Keep Order", color = BmColors.Gold) }
                }
            )
        }

        val summaryVisible by remember(summaryItemIndex) {
            derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.index >= summaryItemIndex } }
        }
        if (totalQty > 0 && !summaryVisible) {
            ExtendedFloatingActionButton(
                onClick = { scope.launch { listState.animateScrollToItem(summaryItemIndex) } },
                containerColor = BmColors.Gold,
                contentColor = BmColors.TextDark,
                modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp)
            ) {
                Text("$totalQty ${if (totalQty == 1) "item" else "items"} · ${BillingCalc.inr(totals.grandTotal)} · ↓ Bill", fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
            }
        }
    }

    if (showCustomDrink) {
        CustomBeverageDialog(
            onDismiss = { showCustomDrink = false },
            onAdd = { name, price, qty, saveToMenu ->
                vm.addCustomBeverage(name, price, qty, saveToMenu)
                showCustomDrink = false
            }
        )
    }

    manualQtyTarget?.let { (label, curQty, onSet) ->
        ManualQtyDialog(
            itemName = label,
            currentQty = curQty,
            onDismiss = { manualQtyTarget = null },
            onConfirm = { newQ ->
                onSet(newQ)
                manualQtyTarget = null
            }
        )
    }

    if (showMoveDlg) {
        val options = db.spaces.filter { s ->
            s.id != curSpaceId && (
                s.type == "parcel" ||
                (s.isGroupableTable() && db.activeOrders.none { s.id in it.linkedSpaceIds } && db.activeOrders.count { it.spaceId == s.id && it.linkedSpaceIds.isEmpty() } < 4) ||
                db.activeOrders.none { it.spaceId == s.id || s.id in it.linkedSpaceIds }
            )
        }
        AlertDialog(
            onDismissRequest = { showMoveDlg = false },
            containerColor = BmColors.BgCard,
            title = { Text("Move Bill To…", color = BmColors.Gold, fontFamily = FontFamily.Serif) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (options.isEmpty()) Text("No empty cabins or tables.", color = BmColors.TextMuted)
                    options.forEach { sp ->
                        OutlinedButton(
                            onClick = { vm.transferCurrentOrder(sp.id); showMoveDlg = false },
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, BmColors.GoldBorder)
                        ) { Text(sp.name, color = BmColors.TextPrimary) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showMoveDlg = false }) { Text("Close", color = BmColors.Gold) } }
        )
    }
}

@Composable
fun ManualQtyDialog(
    itemName: String,
    currentQty: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var qtyText by remember(currentQty) { mutableStateOf(currentQty.toString()) }
    val parsed = qtyText.trim().toIntOrNull()
    val valid = parsed != null && parsed in 0..999

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BmColors.BgCard,
        title = { Text("Enter Quantity", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 19.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(itemName, color = BmColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                OutlinedTextField(
                    value = qtyText,
                    onValueChange = { if (it.length <= 3 && it.all(Char::isDigit)) qtyText = it },
                    label = { Text("Quantity (0–999)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = bmFieldColors()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 2, 5, 10, 20).forEach { q ->
                        Surface(
                            color = BmColors.GoldSoft,
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.weight(1f).clickable { qtyText = q.toString() }
                        ) {
                            Text(q.toString(), color = BmColors.GoldBright, fontWeight = FontWeight.Bold, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 6.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (parsed != null && parsed in 0..999) onConfirm(parsed) },
                enabled = valid,
                colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
            ) { Text(if (parsed == 0) "Remove" else "Set Qty", fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = BmColors.TextSecondary) }
        }
    )
}

@Composable
fun SumLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = BmColors.TextSecondary, fontSize = 13.sp)
        Text(value, color = BmColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun bmFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = BmColors.Gold,
    unfocusedBorderColor = BmColors.GoldBorder,
    focusedTextColor = BmColors.TextPrimary,
    unfocusedTextColor = BmColors.TextPrimary,
    focusedLabelColor = BmColors.Gold,
    unfocusedLabelColor = BmColors.TextSecondary,
    cursorColor = BmColors.Gold,
    focusedContainerColor = BmColors.BgDeep,
    unfocusedContainerColor = BmColors.BgDeep
)
