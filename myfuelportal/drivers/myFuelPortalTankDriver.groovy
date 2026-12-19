/**
 * MyFuelPortal Tank
 *
 * Child device of the MyFuelPortal Manager app; one per tank on the account.
 */

metadata {
    definition(name: "MyFuelPortal Tank", namespace: "myfuelportal", author: "Matt Palermo") {
        capability "Sensor"
        capability "Battery"
        capability "Refresh"

        attribute "tankLevel", "number"
        attribute "gallons", "number"
        attribute "capacity", "number"
        attribute "product", "string"
        attribute "deliveryMode", "string"
        attribute "pricePerGallon", "number"
        attribute "readingDate", "string"
        attribute "lastDelivery", "string"
        attribute "nextDelivery", "string"
        attribute "pendingDelivery", "string"
        attribute "ownership", "string"
        attribute "address", "string"
        attribute "accountBalance", "number"
        attribute "accountNumber", "string"
        attribute "accountName", "string"
        attribute "customerSince", "string"
        attribute "dailyUsage", "number"
        attribute "daysUntilEmpty", "number"
        attribute "daysUntilReorder", "number"
        attribute "emptyDate", "string"
        attribute "reorderDate", "string"
        attribute "costToFill", "number"
        attribute "lastUpdated", "string"
        attribute "chart", "string"
    }

    preferences {
        input "logEnable", "bool", title: "Enable debug logging", defaultValue: false
    }
}

def installed() {
    sendEvent(name: "tankLevel", value: 0, unit: "%")
}

def refresh() {
    parent.refresh()
}

def updateTank(Map tank) {
    if (logEnable) log.debug "updateTank: ${tank}"
    // State keys used by older versions.
    ["usage", "lastDelivery", "fillDate"].each { state.remove(it) }
    Map units = [tankLevel: "%", gallons: "gal", capacity: "gal", pricePerGallon: "\$/gal", accountBalance: "\$"]
    [tankLevel: tank.level, gallons: tank.gallons, capacity: tank.capacity, product: tank.product,
     deliveryMode: tank.deliveryMode, pricePerGallon: tank.pricePerGallon, readingDate: tank.readingDate,
     lastDelivery: tank.lastDelivery, nextDelivery: tank.nextDelivery, pendingDelivery: tank.pendingDelivery, ownership: tank.ownership, address: tank.address, accountBalance: tank.accountBalance,
     accountNumber: tank.accountNumber, accountName: tank.accountName, customerSince: tank.customerSince].each { k, v ->
        if (v != null) sendEvent(name: k, value: v, unit: units[k])
    }
    if (tank.level != null) sendEvent(name: "battery", value: tank.level, unit: "%")
    // Propane fills to 80% of capacity, liquid fuels to 90%.
    def price = tank.pricePerGallon ?: tank.manualPrice
    if (tank.gallons != null && tank.capacity && price) {
        double fill = !tank.product || tank.product =~ /(?i)propane|\bLPG?\b/ ? 0.8 : 0.9
        double cost = Math.max(0d, tank.capacity * fill - tank.gallons) * price
        sendEvent(name: "costToFill", value: Math.round(cost * 100) / 100.0d, unit: "\$")
    }
    if (tank.gallons != null) updateUsage(tank.readingDate ?: today(), tank.gallons, tank.capacity, tank.reorderPct, tank.historyMonths)
    sendEvent(name: "lastUpdated", value: new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone))
}

// One reading per date, kept for historyMonths, each with the weather since the previous reading.
// Usage is the average daily drop over the last 14 days; a rise beyond gauge jitter is a fill, so that day and the day before are skipped.
private void updateUsage(String day, Double gallons, Double capacity, reorderPct, Integer historyMonths) {
    List history = state.readings ?: []
    if (!history || day > history[-1].date) {
        Map row = [date: day, gallons: gallons]
        Map wx = null
        try {
            wx = parent.weather(history ? addDays(history[-1].date, 1) : day, day)
        } catch (MissingMethodException e) {
            // App older than 1.5.0.
        }
        if (wx) {
            row += wx.subMap(["temp", "wind"]).findAll { it.value != null }
            state.weatherUnits = wx.units
        }
        history << row
        String cutoff = addMonths(day, -(historyMonths ?: 12))
        history = history.findAll { it.date >= cutoff }
        state.readings = history
        try {
            drawChart(history, capacity)
        } catch (e) {
            log.warn "chart not saved: ${e.message}"
        }
    }
    String since = addDays(day, -14)
    List readings = history.findAll { it.date >= since }

    double burned = 0, lastDrop = 0
    int counted = 0, lastDays = 0
    for (int i = 1; i < readings.size(); i++) {
        double drop = readings[i - 1].gallons - readings[i].gallons
        int days = daysBetween(readings[i - 1].date, readings[i].date)
        if (isFill(drop, capacity)) {
            // The day before a fill is dropped too, so a low glitch followed by its recovery nets out.
            burned -= lastDrop
            counted -= lastDays
            lastDrop = 0
            lastDays = 0
            continue
        }
        burned += drop
        counted += days
        lastDrop = drop
        lastDays = days
    }
    Double usage = counted < 7 ? null : Math.max(0d, Math.round(burned / counted * 100) / 100.0d)
    int age = Math.max(0, daysBetween(day, today()))
    if (usage != null) sendEvent(name: "dailyUsage", value: usage, unit: "gal/day")
    sendCountdown("daysUntilEmpty", "emptyDate", gallons, usage, age)
    if (capacity && reorderPct) sendCountdown("daysUntilReorder", "reorderDate", gallons - capacity * reorderPct / 100d, usage, age)
}

private void sendCountdown(String daysName, String dateName, double gallonsLeft, Double usage, int age) {
    // At or below the target level: 0 days and today, whatever the usage; above it, nothing until usage is known.
    if (gallonsLeft > 0 && usage == null) return
    boolean never = gallonsLeft > 0 && usage <= 0
    long days = gallonsLeft <= 0 ? 0L : never ? 999L : Math.max(0L, Math.min(999L, (Math.floor(gallonsLeft / usage) as long) - age))
    sendEvent(name: daysName, value: days, unit: "days")
    sendEvent(name: dateName, value: never ? "none" : addDays(today(), days))
}

// A rise beyond gauge jitter.
private boolean isFill(double drop, Double capacity) {
    return drop < -(capacity ? capacity * 0.05 : 10)
}

// Bars: gallons per day between readings, fills left out; lines: temperature and wind on the right axis.
private void drawChart(List rows, Double capacity) {
    if (rows.size() < 2) return
    int w = 720, h = 300, left = 60, right = 60, top = 30, bottom = 30
    int pw = w - left - right, ph = h - top - bottom
    String first = rows[0].date
    Map offset = rows.collectEntries { [it.date, daysBetween(first, it.date)] }
    double span = Math.max(1, offset[rows[-1].date])
    Closure x = { String d -> left + offset[d] / span * pw }
    List bars = []
    for (int i = 1; i < rows.size(); i++) {
        double drop = rows[i - 1].gallons - rows[i].gallons
        if (!isFill(drop, capacity)) bars << [from: rows[i - 1].date, to: rows[i].date, rate: Math.max(0d, drop / (offset[rows[i].date] - offset[rows[i - 1].date]))]
    }
    double barMax = Math.max(0.5d, Math.ceil((bars*.rate.max() ?: 0) * 2) / 2)
    List wx = rows.collectMany { [it.temp, it.wind] }.findAll { it != null }
    double lo = wx ? Math.floor(wx.min() / 10) * 10 : 0, hi = wx ? Math.ceil(wx.max() / 10) * 10 : 10
    if (hi <= lo) hi = lo + 10
    Closure yBar = { double v -> top + ph - v / barMax * ph }
    Closure yWx = { v -> top + ph - (v - lo) / (hi - lo) * ph }
    Closure line = { String key, String style ->
        List pts = rows.findAll { it[key] != null }.collect { "${fmt(x(it.date))},${fmt(yWx(it[key]))}" }
        pts.size() > 1 ? "<polyline points='${pts.join(' ')}' fill='none' ${style}/>" : ""
    }
    Map units = state.weatherUnits ?: [:]
    String svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 ${w} ${h}' font-family='sans-serif' font-size='12'>" +
        "<rect width='${w}' height='${h}' fill='#fff'/>" +
        bars.collect { "<rect x='${fmt(x(it.from) + 1)}' y='${fmt(yBar(it.rate))}' width='${fmt(Math.max(1d, x(it.to) - x(it.from) - 2))}' height='${fmt(top + ph - yBar(it.rate))}' fill='#4a7ab5'/>" }.join() +
        line("temp", "stroke='#e07020' stroke-width='2'") + line("wind", "stroke='#888' stroke-width='2' stroke-dasharray='5 3'") +
        "<line x1='${left}' y1='${top + ph}' x2='${left + pw}' y2='${top + ph}' stroke='#999'/>" +
        "<text x='${left - 6}' y='${top + 4}' text-anchor='end'>${fmt(barMax)}</text><text x='${left - 6}' y='${top + ph}' text-anchor='end'>0</text>" +
        "<text x='${left + pw + 6}' y='${top + 4}'>${fmt(hi)}</text><text x='${left + pw + 6}' y='${top + ph}'>${fmt(lo)}</text>" +
        "<text x='${left}' y='${h - 8}'>${first}</text><text x='${left + pw}' y='${h - 8}' text-anchor='end'>${rows[-1].date}</text>" +
        "<text x='${left}' y='18' fill='#4a7ab5'>gal/day</text><text x='${left + 70}' y='18' fill='#e07020'>temperature ${units.temp ?: ''}</text>" +
        "<text x='${left + 220}' y='18' fill='#888'>wind ${units.wind ?: ''}</text></svg>"
    String file = "myfuelportal-${device.id}.svg"
    uploadHubFile(file, svg.getBytes("UTF-8"))
    sendEvent(name: "chart", value: "<img src='/local/${file}?${rows[-1].date}' style='width:100%'>")
}

private String fmt(double v) {
    return v == Math.rint(v) ? String.valueOf((long) v) : String.format("%.1f", v)
}

String today() {
    return new Date().format("yyyy-MM-dd", location.timeZone)
}

private String addDays(String date, long n) {
    def f = dayFormat()
    return f.format(new Date(f.parse(date).time + n * 86400000L))
}

private String addMonths(String date, int n) {
    def f = dayFormat()
    Calendar c = Calendar.getInstance(f.timeZone)
    c.setTime(f.parse(date))
    c.add(Calendar.MONTH, n)
    return f.format(c.time)
}

private int daysBetween(String from, String to) {
    def f = dayFormat()
    return (int) ((f.parse(to).time - f.parse(from).time) / 86400000L)
}

private java.text.SimpleDateFormat dayFormat() {
    def f = new java.text.SimpleDateFormat("yyyy-MM-dd")
    f.setTimeZone(TimeZone.getTimeZone("UTC"))
    return f
}
