package io.github.opencampingdb.feedback

import io.github.opencampingdb.places.OpenValue

/** The name of a fact about a place, as a release has it, such as `drinking_water`. */
@JvmInline
public value class FactName(override val value: String) : OpenValue {
    /** Why the fact can no longer be sent, or null for one that can. Leave a retired fact out of a report screen. */
    public val retired: String? get() = FactRules.RETIRED[value]

    /** Whether a traveller may report a value for the fact. */
    public fun accepts(value: FactValue): Boolean = retired == null && FactRules.reportable[this.value]?.invoke(value.json) == true

    override fun toString(): String = value

    public companion object {
        /** True when there is a charge, false when free, `donation` when payment is by donation. */
        public val FEE: FactName = FactName("fee")
        public val POWER: FactName = FactName("power")
        public val TENTS: FactName = FactName("tents")

        /** True, false, or `offroad` when only off-road caravans get in. */
        public val CARAVANS: FactName = FactName("caravans")
        public val TOILETS: FactName = FactName("toilets")
        public val SHOWERS: FactName = FactName("showers")
        public val DRINKING_WATER: FactName = FactName("drinking_water")
        public val DUMP_STATION: FactName = FactName("dump_station")

        /** `yes`, `no`, `leashed` or `seasonal`. */
        public val PETS: FactName = FactName("pets")

        /** The months dogs are allowed when [PETS] is `seasonal`, such as `May-Sep`. */
        public val PETS_MONTHS: FactName = FactName("pets_months")

        /** Road access: `2wd`, `awd`, `4wd` or `unknown`. */
        public val ACCESS: FactName = FactName("access")

        /** Who may stay: `public`, `customers`, `permit` or `private`. */
        public val ENTRY: FactName = FactName("entry")

        /** `heavy_vehicles_only`. */
        public val VEHICLE_ACCESS: FactName = FactName("vehicle_access")

        /** The longest stay in hours, days or weeks, such as `20h`, `3d` or `2w`. */
        public val MAX_STAY: FactName = FactName("max_stay")

        /** OpenStreetMap's syntax. See [OpeningHours]. */
        public val OPENING_HOURS: FactName = FactName("opening_hours")
        public val WEBSITE: FactName = FactName("website")
        public val PHONE: FactName = FactName("phone")

        /** For a drinking water point: `tank_fill` or `fountain`. */
        public val WATER_TYPE: FactName = FactName("water_type")

        /** `flush`, `pit`, `chemical` or `dry`. */
        public val TOILET_TYPE: FactName = FactName("toilet_type")
        public val HOT_WATER: FactName = FactName("hot_water")
        public val AIR: FactName = FactName("air")

        /** Who runs the place, up to 200 characters. */
        public val OPERATOR: FactName = FactName("operator")
        public val BOOKING_REQUIRED: FactName = FactName("booking_required")

        /** What a standard site costs, as the place publishes it, such as `57 AUD/night`. See [Charge]. */
        public val CHARGE: FactName = FactName("charge")

        /** Exceptions to [CHARGE], such as `75 AUD/night @ (Dec-Jan)`. See [ChargeCondition]. */
        public val CHARGE_CONDITIONAL: FactName = FactName("charge_conditional")

        /** What a powered site costs, in the same syntax as [CHARGE]. */
        public val CHARGE_POWERED: FactName = FactName("charge_powered")
        public val WHEELCHAIR: FactName = FactName("wheelchair")
        public val GENERATORS: FactName = FactName("generators")
        public val MOTORHOMES: FactName = FactName("motorhomes")
        public val CAMPER_TRAILERS: FactName = FactName("camper_trailers")
        public val MOTORBIKES: FactName = FactName("motorbikes")
        public val BIG_RIGS: FactName = FactName("big_rigs")
        public val NON_DRINKING_WATER: FactName = FactName("non_drinking_water")
        public val LAUNDRY: FactName = FactName("laundry")
        public val KITCHEN: FactName = FactName("kitchen")
        public val BBQ: FactName = FactName("bbq")
        public val DRIVE_THROUGH: FactName = FactName("drive_through")
        public val ENSUITE_SITES: FactName = FactName("ensuite_sites")
        public val BINS: FactName = FactName("bins")
        public val PICNIC_TABLES: FactName = FactName("picnic_tables")
        public val CAMPFIRES: FactName = FactName("campfires")
        public val CABINS: FactName = FactName("cabins")
        public val PUB: FactName = FactName("pub")
        public val SWIMMING: FactName = FactName("swimming")
        public val FISHING: FactName = FactName("fishing")
        public val WALKING_TRACKS: FactName = FactName("walking_tracks")
        public val SCENERY: FactName = FactName("scenery")
        public val WILDLIFE: FactName = FactName("wildlife")
        public val PLAYGROUND: FactName = FactName("playground")
        public val GAMES_ROOM: FactName = FactName("games_room")
        public val SHADE: FactName = FactName("shade")
        public val CYCLING_TRACKS: FactName = FactName("cycling_tracks")
        public val OFFROAD_TRACKS: FactName = FactName("offroad_tracks")
        public val BOAT_RAMP_NEARBY: FactName = FactName("boat_ramp_nearby")
        public val NEAR_ROAD: FactName = FactName("near_road")
        public val TELSTRA_SIGNAL: FactName = FactName("telstra_signal")
        public val MOBILE_SIGNAL: FactName = FactName("mobile_signal")
        public val WIFI: FactName = FactName("wifi")
        public val TV_RECEPTION: FactName = FactName("tv_reception")
        public val PET_SITTING: FactName = FactName("pet_sitting")
        public val FUEL: FactName = FactName("fuel")
        public val LPG: FactName = FactName("lpg")
        public val CAR_WASH: FactName = FactName("car_wash")
        public val VEHICLE_STORAGE: FactName = FactName("vehicle_storage")
        public val SELF_CONTAINED_ONLY: FactName = FactName("self_contained_only")
        public val CROCODILES: FactName = FactName("crocodiles")
        public val SHARKS: FactName = FactName("sharks")
        public val MARINE_STINGERS: FactName = FactName("marine_stingers")

        /** Retired: send the open months in [OPENING_HOURS] with [OpeningHours.withOpenMonths]. A report naming it is refused. */
        public val SEASONAL_CLOSURE: FactName = FactName("seasonal_closure")
        public val DANGEROUS_WHEN_WET: FactName = FactName("dangerous_when_wet")
        public val OVER_50S: FactName = FactName("over_50s")
        public val NUDIST: FactName = FactName("nudist")

        /** The park chain or club, such as `big4`. */
        public val BRAND: FactName = FactName("brand")

        /** The one fact whose value is a [PlaceAddress]. */
        public val ADDRESS: FactName = FactName("address")
        public val EMAIL: FactName = FactName("email")
        public val PHONE_2: FactName = FactName("phone_2")
        public val FACEBOOK: FactName = FactName("facebook")
        public val INSTAGRAM: FactName = FactName("instagram")
        public val TIKTOK: FactName = FactName("tiktok")
        public val X: FactName = FactName("x")

        /** Where to book. Only the place's owner can set it. */
        public val BOOKING_URL: FactName = FactName("booking_url")

        /** Every fact a traveller may report, in the order the JavaScript package lists them. */
        public val reportable: List<FactName> get() = FactRules.reportable.keys.map(::FactName)

        /** Every fact a verified owner may set. */
        public val ownerSettable: List<FactName> get() = FactRules.owned.keys.map(::FactName)

        /** The contact facts and the address, which a `contact` report names instead of a doubt. */
        public val contacts: List<FactName> get() = FactRules.CONTACTS.map(::FactName)

        /** Facts that are plainly true or false, such as `showers` and `wifi`. */
        public val siteFeatures: List<FactName> get() = FactRules.SITE_FEATURES.map(::FactName)
    }
}
