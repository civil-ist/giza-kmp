package mobi.giza.compose.ui.emoji

import mobi.giza.compose.nostr.ChatReactions

/**
 * Clean, multiplatform Unicode emoji catalog for Giza's emoji picker and reaction sheets.
 */
object EmojiCatalog {
    const val DEFAULT_SEARCH_LIMIT = 96

    enum class EmojiCategory(val id: String) {
        RECENT("recent"),
        SMILEYS_AND_PEOPLE("smileys"),
        ANIMALS_AND_NATURE("animals"),
        FOOD_AND_DRINK("food"),
        ACTIVITIES("activities"),
        TRAVEL_AND_PLACES("travel"),
        OBJECTS("objects"),
        SYMBOLS("symbols"),
        FLAGS("flags"),
    }

    data class EmojiEntry(
        val emoji: String,
        val name: String,
        val category: EmojiCategory,
        val keywords: List<String>,
    ) {
        private val normalizedName = name.lowercase()
        private val normalizedKeywords = keywords.map { it.lowercase() }

        /** Rank of match quality against a trimmed, lowercased query, or null when unmatched. */
        fun matchRank(normalizedQuery: String): Int? = when {
            normalizedName == normalizedQuery -> 0
            normalizedName.startsWith(normalizedQuery) -> 1
            normalizedKeywords.any { it == normalizedQuery } -> 2
            normalizedKeywords.any { it.startsWith(normalizedQuery) } -> 3
            normalizedName.contains(normalizedQuery) -> 4
            normalizedKeywords.any { it.contains(normalizedQuery) } -> 5
            else -> null
        }
    }

    data class EmojiSection(
        val category: EmojiCategory,
        val emojis: List<String>,
    )

    private fun entry(
        emoji: String,
        name: String,
        category: EmojiCategory,
        vararg keywords: String,
    ) = EmojiEntry(emoji = emoji, name = name, category = category, keywords = keywords.toList())

    val ALL: List<EmojiEntry> = listOf(
        // Smileys & People
        entry("😀", "grinning face", EmojiCategory.SMILEYS_AND_PEOPLE, "smile", "happy", "grin", "cheerful"),
        entry("😃", "grinning face with big eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "happy", "smile", "joy", "yay"),
        entry("😄", "grinning face with smiling eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "happy", "laugh", "smile"),
        entry("😁", "beaming face with smiling eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "grin", "happy", "smile"),
        entry("😆", "grinning squinting face", EmojiCategory.SMILEYS_AND_PEOPLE, "laugh", "haha", "lol", "happy"),
        entry("😅", "grinning face with sweat", EmojiCategory.SMILEYS_AND_PEOPLE, "phew", "nervous", "sweat", "relief"),
        entry("🤣", "rolling on the floor laughing", EmojiCategory.SMILEYS_AND_PEOPLE, "rofl", "lmao", "lol", "funny"),
        entry("😂", "face with tears of joy", EmojiCategory.SMILEYS_AND_PEOPLE, "laugh", "cry", "funny", "lol", "haha"),
        entry("🙂", "slightly smiling face", EmojiCategory.SMILEYS_AND_PEOPLE, "smile", "ok", "fine"),
        entry("🙃", "upside-down face", EmojiCategory.SMILEYS_AND_PEOPLE, "silly", "sarcasm", "ironic"),
        entry("😉", "winking face", EmojiCategory.SMILEYS_AND_PEOPLE, "wink", "flirt", "joke"),
        entry("😊", "smiling face with smiling eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "blush", "warm", "happy"),
        entry("😇", "smiling face with halo", EmojiCategory.SMILEYS_AND_PEOPLE, "angel", "innocent", "blessed"),
        entry("🥰", "smiling face with hearts", EmojiCategory.SMILEYS_AND_PEOPLE, "love", "adore", "affection"),
        entry("😍", "smiling face with heart-eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "love", "crush", "heart"),
        entry("🤩", "star-struck", EmojiCategory.SMILEYS_AND_PEOPLE, "wow", "amazing", "excited", "star"),
        entry("😘", "face blowing a kiss", EmojiCategory.SMILEYS_AND_PEOPLE, "kiss", "love", "muah"),
        entry("😋", "face savoring food", EmojiCategory.SMILEYS_AND_PEOPLE, "yum", "delicious", "tasty"),
        entry("😛", "face with tongue", EmojiCategory.SMILEYS_AND_PEOPLE, "tongue", "playful", "silly"),
        entry("😜", "winking face with tongue", EmojiCategory.SMILEYS_AND_PEOPLE, "crazy", "wink", "joke"),
        entry("🤪", "zany face", EmojiCategory.SMILEYS_AND_PEOPLE, "goofy", "wild", "crazy"),
        entry("🤨", "face with raised eyebrow", EmojiCategory.SMILEYS_AND_PEOPLE, "skeptical", "suspicious", "hmm"),
        entry("🧐", "face with monocle", EmojiCategory.SMILEYS_AND_PEOPLE, "inspect", "curious", "fancy"),
        entry("🤓", "nerd face", EmojiCategory.SMILEYS_AND_PEOPLE, "geek", "smart", "glasses"),
        entry("😎", "smiling face with sunglasses", EmojiCategory.SMILEYS_AND_PEOPLE, "cool", "chill", "shades"),
        entry("🥳", "partying face", EmojiCategory.SMILEYS_AND_PEOPLE, "party", "celebrate", "birthday"),
        entry("😏", "smirking face", EmojiCategory.SMILEYS_AND_PEOPLE, "smirk", "smug", "sly"),
        entry("😒", "unamused face", EmojiCategory.SMILEYS_AND_PEOPLE, "meh", "bored", "annoyed"),
        entry("😞", "disappointed face", EmojiCategory.SMILEYS_AND_PEOPLE, "sad", "bummed", "down"),
        entry("😔", "pensive face", EmojiCategory.SMILEYS_AND_PEOPLE, "sad", "thoughtful", "sorry"),
        entry("😟", "worried face", EmojiCategory.SMILEYS_AND_PEOPLE, "concerned", "anxious", "worry"),
        entry("😕", "confused face", EmojiCategory.SMILEYS_AND_PEOPLE, "unsure", "confused", "hm"),
        entry("🙁", "slightly frowning face", EmojiCategory.SMILEYS_AND_PEOPLE, "sad", "frown"),
        entry("😣", "persevering face", EmojiCategory.SMILEYS_AND_PEOPLE, "struggle", "frustrated"),
        entry("😖", "confounded face", EmojiCategory.SMILEYS_AND_PEOPLE, "cringe", "upset"),
        entry("😫", "tired face", EmojiCategory.SMILEYS_AND_PEOPLE, "exhausted", "ugh", "tired"),
        entry("😩", "weary face", EmojiCategory.SMILEYS_AND_PEOPLE, "tired", "dramatic", "weary"),
        entry("🥺", "pleading face", EmojiCategory.SMILEYS_AND_PEOPLE, "please", "puppy", "beg"),
        entry("😢", "crying face", EmojiCategory.SMILEYS_AND_PEOPLE, "sad", "tear", "cry"),
        entry("😭", "loudly crying face", EmojiCategory.SMILEYS_AND_PEOPLE, "sob", "cry", "sad", "tears"),
        entry("😤", "face with steam from nose", EmojiCategory.SMILEYS_AND_PEOPLE, "angry", "huff", "triumph"),
        entry("😠", "angry face", EmojiCategory.SMILEYS_AND_PEOPLE, "mad", "angry", "upset"),
        entry("😡", "enraged face", EmojiCategory.SMILEYS_AND_PEOPLE, "furious", "rage", "mad"),
        entry("🤬", "face with symbols on mouth", EmojiCategory.SMILEYS_AND_PEOPLE, "swear", "curse", "mad"),
        entry("🤯", "exploding head", EmojiCategory.SMILEYS_AND_PEOPLE, "mindblown", "shock", "wow"),
        entry("😳", "flushed face", EmojiCategory.SMILEYS_AND_PEOPLE, "embarrassed", "blush", "shocked"),
        entry("🥵", "hot face", EmojiCategory.SMILEYS_AND_PEOPLE, "heat", "sweat", "spicy"),
        entry("🥶", "cold face", EmojiCategory.SMILEYS_AND_PEOPLE, "freezing", "ice", "cold"),
        entry("😱", "face screaming in fear", EmojiCategory.SMILEYS_AND_PEOPLE, "omg", "scream", "scared"),
        entry("😨", "fearful face", EmojiCategory.SMILEYS_AND_PEOPLE, "scared", "afraid", "fear"),
        entry("😰", "anxious face with sweat", EmojiCategory.SMILEYS_AND_PEOPLE, "nervous", "sweat", "yikes"),
        entry("😥", "sad but relieved face", EmojiCategory.SMILEYS_AND_PEOPLE, "phew", "disappointed"),
        entry("🤗", "smiling face with open hands", EmojiCategory.SMILEYS_AND_PEOPLE, "hug", "warm", "welcome"),
        entry("🤔", "thinking face", EmojiCategory.SMILEYS_AND_PEOPLE, "think", "hmm", "ponder", "wonder"),
        entry("🫡", "saluting face", EmojiCategory.SMILEYS_AND_PEOPLE, "salute", "respect", "yes sir"),
        entry("🤭", "face with hand over mouth", EmojiCategory.SMILEYS_AND_PEOPLE, "oops", "giggle", "secret"),
        entry("🫢", "face with open eyes and hand over mouth", EmojiCategory.SMILEYS_AND_PEOPLE, "gasp", "omg", "surprise"),
        entry("🫣", "face with peeking eye", EmojiCategory.SMILEYS_AND_PEOPLE, "peek", "shy", "nervous"),
        entry("🤫", "shushing face", EmojiCategory.SMILEYS_AND_PEOPLE, "shh", "quiet", "secret"),
        entry("🤥", "lying face", EmojiCategory.SMILEYS_AND_PEOPLE, "lie", "pinocchio"),
        entry("😶", "face without mouth", EmojiCategory.SMILEYS_AND_PEOPLE, "speechless", "silent"),
        entry("😐", "neutral face", EmojiCategory.SMILEYS_AND_PEOPLE, "meh", "blank", "deadpan"),
        entry("😑", "expressionless face", EmojiCategory.SMILEYS_AND_PEOPLE, "blank", "unimpressed"),
        entry("😬", "grimacing face", EmojiCategory.SMILEYS_AND_PEOPLE, "awkward", "yikes", "cringe"),
        entry("🫠", "melting face", EmojiCategory.SMILEYS_AND_PEOPLE, "melt", "embarrassed", "sarcasm"),
        entry("🙄", "face with rolling eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "eyeroll", "whatever", "ugh"),
        entry("😯", "hushed face", EmojiCategory.SMILEYS_AND_PEOPLE, "surprised", "whoa"),
        entry("😦", "frowning face with open mouth", EmojiCategory.SMILEYS_AND_PEOPLE, "shocked", "uh oh"),
        entry("😮", "face with open mouth", EmojiCategory.SMILEYS_AND_PEOPLE, "wow", "surprised", "omg"),
        entry("😲", "astonished face", EmojiCategory.SMILEYS_AND_PEOPLE, "amazed", "shocked", "wow"),
        entry("🥱", "yawning face", EmojiCategory.SMILEYS_AND_PEOPLE, "sleepy", "bored", "yawn"),
        entry("😴", "sleeping face", EmojiCategory.SMILEYS_AND_PEOPLE, "sleep", "zzz", "nap"),
        entry("🤤", "drooling face", EmojiCategory.SMILEYS_AND_PEOPLE, "yum", "drool"),
        entry("😪", "sleepy face", EmojiCategory.SMILEYS_AND_PEOPLE, "tired", "sleep"),
        entry("😵", "face with crossed-out eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "dizzy", "knocked out"),
        entry("😵‍💫", "face with spiral eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "confused", "dizzy", "woozy"),
        entry("🤐", "zipper-mouth face", EmojiCategory.SMILEYS_AND_PEOPLE, "secret", "quiet", "zip"),
        entry("🥴", "woozy face", EmojiCategory.SMILEYS_AND_PEOPLE, "dizzy", "tipsy", "wavy"),
        entry("🤢", "nauseated face", EmojiCategory.SMILEYS_AND_PEOPLE, "sick", "gross", "ew"),
        entry("🤮", "face vomiting", EmojiCategory.SMILEYS_AND_PEOPLE, "sick", "barf", "gross"),
        entry("🤧", "sneezing face", EmojiCategory.SMILEYS_AND_PEOPLE, "sneeze", "sick", "cold"),
        entry("😷", "face with medical mask", EmojiCategory.SMILEYS_AND_PEOPLE, "mask", "sick", "doctor"),
        entry("🤒", "face with thermometer", EmojiCategory.SMILEYS_AND_PEOPLE, "fever", "sick"),
        entry("🤕", "face with head-bandage", EmojiCategory.SMILEYS_AND_PEOPLE, "hurt", "ouch", "injury"),
        entry("🤑", "money-mouth face", EmojiCategory.SMILEYS_AND_PEOPLE, "money", "rich", "cash"),
        entry("🤠", "cowboy hat face", EmojiCategory.SMILEYS_AND_PEOPLE, "cowboy", "yeehaw", "western"),
        entry("😈", "smiling face with horns", EmojiCategory.SMILEYS_AND_PEOPLE, "devil", "mischief"),
        entry("👻", "ghost", EmojiCategory.SMILEYS_AND_PEOPLE, "boo", "spooky", "halloween"),
        entry("💀", "skull", EmojiCategory.SMILEYS_AND_PEOPLE, "dead", "lmao", "skeleton"),
        entry("👽", "alien", EmojiCategory.SMILEYS_AND_PEOPLE, "ufo", "space", "et"),
        entry("🤖", "robot", EmojiCategory.SMILEYS_AND_PEOPLE, "bot", "ai", "agent"),
        entry("💩", "pile of poo", EmojiCategory.SMILEYS_AND_PEOPLE, "poop", "crap"),
        entry("🤡", "clown face", EmojiCategory.SMILEYS_AND_PEOPLE, "clown", "circus", "silly"),
        entry("🙈", "see-no-evil monkey", EmojiCategory.SMILEYS_AND_PEOPLE, "shy", "hide", "oops"),
        entry("🙉", "hear-no-evil monkey", EmojiCategory.SMILEYS_AND_PEOPLE, "monkey", "ignore"),
        entry("🙊", "speak-no-evil monkey", EmojiCategory.SMILEYS_AND_PEOPLE, "oops", "secret"),
        entry("👋", "waving hand", EmojiCategory.SMILEYS_AND_PEOPLE, "hello", "hi", "bye", "wave"),
        entry("🤚", "raised back of hand", EmojiCategory.SMILEYS_AND_PEOPLE, "hand", "stop"),
        entry("✋", "raised hand", EmojiCategory.SMILEYS_AND_PEOPLE, "stop", "high five", "hand"),
        entry("🖖", "vulcan salute", EmojiCategory.SMILEYS_AND_PEOPLE, "spock", "live long"),
        entry("👌", "OK hand", EmojiCategory.SMILEYS_AND_PEOPLE, "ok", "okay", "perfect", "nice"),
        entry("🤌", "pinched fingers", EmojiCategory.SMILEYS_AND_PEOPLE, "italian", "chef kiss", "what"),
        entry("🤏", "pinching hand", EmojiCategory.SMILEYS_AND_PEOPLE, "tiny", "little", "small"),
        entry("✌️", "victory hand", EmojiCategory.SMILEYS_AND_PEOPLE, "peace", "victory", "two"),
        entry("🤞", "crossed fingers", EmojiCategory.SMILEYS_AND_PEOPLE, "luck", "hope", "wish"),
        entry("🫰", "hand with index finger and thumb crossed", EmojiCategory.SMILEYS_AND_PEOPLE, "snap", "heart", "money"),
        entry("🤟", "love-you gesture", EmojiCategory.SMILEYS_AND_PEOPLE, "love", "rock"),
        entry("🤘", "sign of the horns", EmojiCategory.SMILEYS_AND_PEOPLE, "rock", "metal"),
        entry("🤙", "call me hand", EmojiCategory.SMILEYS_AND_PEOPLE, "shaka", "hang loose", "call"),
        entry("👈", "backhand index pointing left", EmojiCategory.SMILEYS_AND_PEOPLE, "left", "point"),
        entry("👉", "backhand index pointing right", EmojiCategory.SMILEYS_AND_PEOPLE, "right", "point"),
        entry("👆", "backhand index pointing up", EmojiCategory.SMILEYS_AND_PEOPLE, "up", "point"),
        entry("👇", "backhand index pointing down", EmojiCategory.SMILEYS_AND_PEOPLE, "down", "point"),
        entry("👍", "thumbs up", EmojiCategory.SMILEYS_AND_PEOPLE, "like", "yes", "good", "+1", "approve", "ok"),
        entry("👎", "thumbs down", EmojiCategory.SMILEYS_AND_PEOPLE, "dislike", "no", "bad", "-1"),
        entry("✊", "raised fist", EmojiCategory.SMILEYS_AND_PEOPLE, "solidarity", "power", "fist"),
        entry("👊", "oncoming fist", EmojiCategory.SMILEYS_AND_PEOPLE, "fist bump", "boom", "bro"),
        entry("👏", "clapping hands", EmojiCategory.SMILEYS_AND_PEOPLE, "clap", "bravo", "applause", "congrats"),
        entry("🙌", "raising hands", EmojiCategory.SMILEYS_AND_PEOPLE, "hooray", "praise", "celebrate"),
        entry("🫶", "heart hands", EmojiCategory.SMILEYS_AND_PEOPLE, "love", "heart", "thanks"),
        entry("🤝", "handshake", EmojiCategory.SMILEYS_AND_PEOPLE, "deal", "agree", "partner"),
        entry("🙏", "folded hands", EmojiCategory.SMILEYS_AND_PEOPLE, "please", "thanks", "pray", "gratitude"),
        entry("💪", "flexed biceps", EmojiCategory.SMILEYS_AND_PEOPLE, "strong", "muscle", "gym", "power"),
        entry("👀", "eyes", EmojiCategory.SMILEYS_AND_PEOPLE, "look", "see", "watch", "peep"),
        entry("🧠", "brain", EmojiCategory.SMILEYS_AND_PEOPLE, "smart", "think", "mind"),
        entry("🙇", "person bowing", EmojiCategory.SMILEYS_AND_PEOPLE, "sorry", "respect", "bow"),
        entry("🤦", "person facepalming", EmojiCategory.SMILEYS_AND_PEOPLE, "facepalm", "smh", "doh"),
        entry("🤷", "person shrugging", EmojiCategory.SMILEYS_AND_PEOPLE, "shrug", "idk", "dunno", "maybe"),
        entry("🙋", "person raising hand", EmojiCategory.SMILEYS_AND_PEOPLE, "question", "me", "volunteer"),
        entry("🧑‍💻", "technologist", EmojiCategory.SMILEYS_AND_PEOPLE, "coder", "developer", "computer"),

        // Animals & Nature
        entry("🐶", "dog face", EmojiCategory.ANIMALS_AND_NATURE, "puppy", "dog", "pet"),
        entry("🐱", "cat face", EmojiCategory.ANIMALS_AND_NATURE, "kitty", "cat", "pet"),
        entry("🐭", "mouse face", EmojiCategory.ANIMALS_AND_NATURE, "mouse", "rodent"),
        entry("🐹", "hamster", EmojiCategory.ANIMALS_AND_NATURE, "hamster", "pet"),
        entry("🐰", "rabbit face", EmojiCategory.ANIMALS_AND_NATURE, "bunny", "rabbit"),
        entry("🦊", "fox", EmojiCategory.ANIMALS_AND_NATURE, "fox", "clever"),
        entry("🐻", "bear", EmojiCategory.ANIMALS_AND_NATURE, "bear", "cub"),
        entry("🐼", "panda", EmojiCategory.ANIMALS_AND_NATURE, "panda", "bear"),
        entry("🐨", "koala", EmojiCategory.ANIMALS_AND_NATURE, "koala"),
        entry("🦁", "lion", EmojiCategory.ANIMALS_AND_NATURE, "lion", "king"),
        entry("🐸", "frog", EmojiCategory.ANIMALS_AND_NATURE, "frog", "toad"),
        entry("🐵", "monkey face", EmojiCategory.ANIMALS_AND_NATURE, "monkey", "ape"),
        entry("🐧", "penguin", EmojiCategory.ANIMALS_AND_NATURE, "penguin", "linux"),
        entry("🐦", "bird", EmojiCategory.ANIMALS_AND_NATURE, "bird", "tweet"),
        entry("🦅", "eagle", EmojiCategory.ANIMALS_AND_NATURE, "eagle", "bird"),
        entry("🦉", "owl", EmojiCategory.ANIMALS_AND_NATURE, "owl", "wise", "night"),
        entry("🦆", "duck", EmojiCategory.ANIMALS_AND_NATURE, "duck", "quack"),
        entry("🐝", "honeybee", EmojiCategory.ANIMALS_AND_NATURE, "bee", "honey", "buzz"),
        entry("🦋", "butterfly", EmojiCategory.ANIMALS_AND_NATURE, "butterfly", "nature"),
        entry("🐞", "lady beetle", EmojiCategory.ANIMALS_AND_NATURE, "ladybug", "bug"),
        entry("🐢", "turtle", EmojiCategory.ANIMALS_AND_NATURE, "turtle", "slow"),
        entry("🐍", "snake", EmojiCategory.ANIMALS_AND_NATURE, "snake", "python"),
        entry("🦕", "sauropod", EmojiCategory.ANIMALS_AND_NATURE, "dinosaur", "dino"),
        entry("🐙", "octopus", EmojiCategory.ANIMALS_AND_NATURE, "octopus", "tentacles"),
        entry("🐳", "spouting whale", EmojiCategory.ANIMALS_AND_NATURE, "whale", "ocean"),
        entry("🐬", "dolphin", EmojiCategory.ANIMALS_AND_NATURE, "dolphin", "ocean"),
        entry("🦈", "shark", EmojiCategory.ANIMALS_AND_NATURE, "shark", "ocean"),
        entry("🦄", "unicorn", EmojiCategory.ANIMALS_AND_NATURE, "unicorn", "magic"),
        entry("🌸", "cherry blossom", EmojiCategory.ANIMALS_AND_NATURE, "flower", "spring", "sakura"),
        entry("🌹", "rose", EmojiCategory.ANIMALS_AND_NATURE, "flower", "love", "romance"),
        entry("🌻", "sunflower", EmojiCategory.ANIMALS_AND_NATURE, "flower", "sun"),
        entry("🌱", "seedling", EmojiCategory.ANIMALS_AND_NATURE, "plant", "sprout", "grow"),
        entry("🌲", "evergreen tree", EmojiCategory.ANIMALS_AND_NATURE, "tree", "forest", "pine"),
        entry("🌳", "deciduous tree", EmojiCategory.ANIMALS_AND_NATURE, "tree", "forest"),
        entry("🌵", "cactus", EmojiCategory.ANIMALS_AND_NATURE, "desert", "plant"),
        entry("🍀", "four leaf clover", EmojiCategory.ANIMALS_AND_NATURE, "luck", "clover", "irish"),
        entry("🍁", "maple leaf", EmojiCategory.ANIMALS_AND_NATURE, "autumn", "fall", "leaf"),
        entry("🍄", "mushroom", EmojiCategory.ANIMALS_AND_NATURE, "mushroom", "fungi"),
        entry("🌍", "globe showing Europe-Africa", EmojiCategory.ANIMALS_AND_NATURE, "earth", "world", "planet"),
        entry("🌙", "crescent moon", EmojiCategory.ANIMALS_AND_NATURE, "moon", "night", "sleep"),
        entry("☀️", "sun", EmojiCategory.ANIMALS_AND_NATURE, "sun", "sunny", "bright", "day"),
        entry("⭐", "star", EmojiCategory.ANIMALS_AND_NATURE, "star", "favorite"),
        entry("🌟", "glowing star", EmojiCategory.ANIMALS_AND_NATURE, "sparkle", "star", "shine"),
        entry("⚡", "high voltage", EmojiCategory.ANIMALS_AND_NATURE, "lightning", "zap", "fast", "bolt"),
        entry("🔥", "fire", EmojiCategory.ANIMALS_AND_NATURE, "lit", "hot", "flame", "burn"),
        entry("🌈", "rainbow", EmojiCategory.ANIMALS_AND_NATURE, "rainbow", "colors"),
        entry("☁️", "cloud", EmojiCategory.ANIMALS_AND_NATURE, "cloud", "weather"),
        entry("❄️", "snowflake", EmojiCategory.ANIMALS_AND_NATURE, "snow", "cold", "winter"),
        entry("💧", "droplet", EmojiCategory.ANIMALS_AND_NATURE, "water", "drop", "tear"),
        entry("🌊", "water wave", EmojiCategory.ANIMALS_AND_NATURE, "ocean", "sea", "wave"),

        // Food & Drink
        entry("🍎", "red apple", EmojiCategory.FOOD_AND_DRINK, "apple", "fruit"),
        entry("🍊", "tangerine", EmojiCategory.FOOD_AND_DRINK, "orange", "fruit"),
        entry("🍋", "lemon", EmojiCategory.FOOD_AND_DRINK, "lemon", "citrus", "sour"),
        entry("🍌", "banana", EmojiCategory.FOOD_AND_DRINK, "banana", "fruit"),
        entry("🍉", "watermelon", EmojiCategory.FOOD_AND_DRINK, "watermelon", "summer"),
        entry("🍇", "grapes", EmojiCategory.FOOD_AND_DRINK, "grapes", "wine", "fruit"),
        entry("🍓", "strawberry", EmojiCategory.FOOD_AND_DRINK, "strawberry", "berry"),
        entry("🍒", "cherries", EmojiCategory.FOOD_AND_DRINK, "cherry", "fruit"),
        entry("🍑", "peach", EmojiCategory.FOOD_AND_DRINK, "peach", "fruit"),
        entry("🥭", "mango", EmojiCategory.FOOD_AND_DRINK, "mango", "fruit"),
        entry("🍍", "pineapple", EmojiCategory.FOOD_AND_DRINK, "pineapple", "tropical"),
        entry("🥑", "avocado", EmojiCategory.FOOD_AND_DRINK, "avocado", "guac"),
        entry("🌶️", "hot pepper", EmojiCategory.FOOD_AND_DRINK, "spicy", "chili", "pepper"),
        entry("🍞", "bread", EmojiCategory.FOOD_AND_DRINK, "bread", "toast", "loaf"),
        entry("🥐", "croissant", EmojiCategory.FOOD_AND_DRINK, "croissant", "pastry", "breakfast"),
        entry("🧀", "cheese wedge", EmojiCategory.FOOD_AND_DRINK, "cheese"),
        entry("🥚", "egg", EmojiCategory.FOOD_AND_DRINK, "egg", "breakfast"),
        entry("🥞", "pancakes", EmojiCategory.FOOD_AND_DRINK, "pancakes", "breakfast"),
        entry("🍔", "hamburger", EmojiCategory.FOOD_AND_DRINK, "burger", "fast food"),
        entry("🍟", "french fries", EmojiCategory.FOOD_AND_DRINK, "fries", "chips"),
        entry("🍕", "pizza", EmojiCategory.FOOD_AND_DRINK, "pizza", "slice"),
        entry("🌮", "taco", EmojiCategory.FOOD_AND_DRINK, "taco", "mexican"),
        entry("🍣", "sushi", EmojiCategory.FOOD_AND_DRINK, "sushi", "japanese"),
        entry("🍜", "steaming bowl", EmojiCategory.FOOD_AND_DRINK, "ramen", "noodles", "soup"),
        entry("🍝", "spaghetti", EmojiCategory.FOOD_AND_DRINK, "pasta", "spaghetti"),
        entry("🥗", "green salad", EmojiCategory.FOOD_AND_DRINK, "salad", "healthy"),
        entry("🍿", "popcorn", EmojiCategory.FOOD_AND_DRINK, "popcorn", "movie", "drama"),
        entry("🍩", "doughnut", EmojiCategory.FOOD_AND_DRINK, "donut", "sweet"),
        entry("🍪", "cookie", EmojiCategory.FOOD_AND_DRINK, "cookie", "sweet"),
        entry("🎂", "birthday cake", EmojiCategory.FOOD_AND_DRINK, "cake", "birthday", "celebrate"),
        entry("🍰", "shortcake", EmojiCategory.FOOD_AND_DRINK, "cake", "dessert"),
        entry("🍫", "chocolate bar", EmojiCategory.FOOD_AND_DRINK, "chocolate", "candy"),
        entry("🍦", "soft ice cream", EmojiCategory.FOOD_AND_DRINK, "ice cream", "dessert"),
        entry("☕", "hot beverage", EmojiCategory.FOOD_AND_DRINK, "coffee", "tea", "cafe", "morning"),
        entry("🍵", "teacup without handle", EmojiCategory.FOOD_AND_DRINK, "tea", "matcha", "green tea"),
        entry("🍺", "beer mug", EmojiCategory.FOOD_AND_DRINK, "beer", "cheers", "drink"),
        entry("🍻", "clinking beer mugs", EmojiCategory.FOOD_AND_DRINK, "cheers", "beer", "celebrate"),
        entry("🥂", "clinking glasses", EmojiCategory.FOOD_AND_DRINK, "cheers", "toast", "champagne"),
        entry("🍷", "wine glass", EmojiCategory.FOOD_AND_DRINK, "wine", "drink"),
        entry("🥃", "tumbler glass", EmojiCategory.FOOD_AND_DRINK, "whiskey", "bourbon", "drink"),

        // Activities
        entry("⚽", "soccer ball", EmojiCategory.ACTIVITIES, "soccer", "football", "sport"),
        entry("🏀", "basketball", EmojiCategory.ACTIVITIES, "basketball", "sport"),
        entry("🏈", "american football", EmojiCategory.ACTIVITIES, "football", "nfl"),
        entry("⚾", "baseball", EmojiCategory.ACTIVITIES, "baseball", "sport"),
        entry("🎾", "tennis", EmojiCategory.ACTIVITIES, "tennis", "sport"),
        entry("🏐", "volleyball", EmojiCategory.ACTIVITIES, "volleyball", "sport"),
        entry("🎱", "pool 8 ball", EmojiCategory.ACTIVITIES, "billiards", "8ball"),
        entry("🏓", "ping pong", EmojiCategory.ACTIVITIES, "table tennis", "ping pong"),
        entry("🏆", "trophy", EmojiCategory.ACTIVITIES, "winner", "champion", "prize", "award"),
        entry("🥇", "1st place medal", EmojiCategory.ACTIVITIES, "gold", "first", "winner"),
        entry("🥈", "2nd place medal", EmojiCategory.ACTIVITIES, "silver", "second"),
        entry("🥉", "3rd place medal", EmojiCategory.ACTIVITIES, "bronze", "third"),
        entry("🎯", "bullseye", EmojiCategory.ACTIVITIES, "target", "goal", "dart", "exact"),
        entry("🎮", "video game", EmojiCategory.ACTIVITIES, "gaming", "controller", "play"),
        entry("🎲", "game die", EmojiCategory.ACTIVITIES, "dice", "random", "luck"),
        entry("♟️", "chess pawn", EmojiCategory.ACTIVITIES, "chess", "strategy"),
        entry("🎨", "artist palette", EmojiCategory.ACTIVITIES, "art", "paint", "design"),
        entry("🎬", "clapper board", EmojiCategory.ACTIVITIES, "movie", "film", "cinema"),
        entry("🎤", "microphone", EmojiCategory.ACTIVITIES, "sing", "mic", "karaoke", "podcast"),
        entry("🎧", "headphone", EmojiCategory.ACTIVITIES, "music", "listen", "audio"),
        entry("🎵", "musical note", EmojiCategory.ACTIVITIES, "music", "song", "note"),
        entry("🎶", "musical notes", EmojiCategory.ACTIVITIES, "music", "melody"),
        entry("🎸", "guitar", EmojiCategory.ACTIVITIES, "guitar", "rock", "music"),
        entry("🎹", "musical keyboard", EmojiCategory.ACTIVITIES, "piano", "music"),
        entry("🎉", "party popper", EmojiCategory.ACTIVITIES, "celebrate", "tada", "congrats", "party"),
        entry("🎊", "confetti ball", EmojiCategory.ACTIVITIES, "party", "celebrate"),
        entry("🎈", "balloon", EmojiCategory.ACTIVITIES, "party", "birthday"),
        entry("🎁", "wrapped gift", EmojiCategory.ACTIVITIES, "present", "gift", "birthday"),
        entry("✨", "sparkles", EmojiCategory.ACTIVITIES, "magic", "shine", "clean", "new"),

        // Travel & Places
        entry("🚗", "automobile", EmojiCategory.TRAVEL_AND_PLACES, "car", "drive", "auto"),
        entry("🚕", "taxi", EmojiCategory.TRAVEL_AND_PLACES, "cab", "taxi"),
        entry("🚌", "bus", EmojiCategory.TRAVEL_AND_PLACES, "bus", "transit"),
        entry("🚲", "bicycle", EmojiCategory.TRAVEL_AND_PLACES, "bike", "cycle"),
        entry("🚂", "locomotive", EmojiCategory.TRAVEL_AND_PLACES, "train", "rail"),
        entry("✈️", "airplane", EmojiCategory.TRAVEL_AND_PLACES, "flight", "plane", "travel"),
        entry("🚀", "rocket", EmojiCategory.TRAVEL_AND_PLACES, "launch", "ship", "space", "fast"),
        entry("🛸", "flying saucer", EmojiCategory.TRAVEL_AND_PLACES, "ufo", "alien"),
        entry("⛵", "sailboat", EmojiCategory.TRAVEL_AND_PLACES, "boat", "sail"),
        entry("⚓", "anchor", EmojiCategory.TRAVEL_AND_PLACES, "ship", "sea", "anchor"),
        entry("🗺️", "world map", EmojiCategory.TRAVEL_AND_PLACES, "map", "travel"),
        entry("🧭", "compass", EmojiCategory.TRAVEL_AND_PLACES, "navigate", "direction"),
        entry("🏔️", "snow-capped mountain", EmojiCategory.TRAVEL_AND_PLACES, "mountain", "peak"),
        entry("🏕️", "camping", EmojiCategory.TRAVEL_AND_PLACES, "tent", "camp", "outdoors"),
        entry("🏖️", "beach with umbrella", EmojiCategory.TRAVEL_AND_PLACES, "beach", "vacation"),
        entry("🏠", "house", EmojiCategory.TRAVEL_AND_PLACES, "home", "house"),
        entry("🏢", "office building", EmojiCategory.TRAVEL_AND_PLACES, "office", "work"),
        entry("🏛️", "classical building", EmojiCategory.TRAVEL_AND_PLACES, "institution", "bank", "giza"),
        entry("🗼", "Tokyo tower", EmojiCategory.TRAVEL_AND_PLACES, "tower", "landmark"),
        entry("🗽", "statue of liberty", EmojiCategory.TRAVEL_AND_PLACES, "liberty", "new york"),
        entry("🌋", "volcano", EmojiCategory.TRAVEL_AND_PLACES, "volcano", "eruption"),
        entry("🌅", "sunrise", EmojiCategory.TRAVEL_AND_PLACES, "morning", "sunrise"),
        entry("🌃", "night with stars", EmojiCategory.TRAVEL_AND_PLACES, "night", "city"),

        // Objects
        entry("⌚", "watch", EmojiCategory.OBJECTS, "time", "clock", "watch"),
        entry("📱", "mobile phone", EmojiCategory.OBJECTS, "phone", "mobile", "smartphone"),
        entry("💻", "laptop", EmojiCategory.OBJECTS, "computer", "pc", "code", "dev"),
        entry("🖥️", "desktop computer", EmojiCategory.OBJECTS, "desktop", "screen", "monitor"),
        entry("⌨️", "keyboard", EmojiCategory.OBJECTS, "type", "keyboard"),
        entry("📷", "camera", EmojiCategory.OBJECTS, "photo", "camera"),
        entry("📺", "television", EmojiCategory.OBJECTS, "tv", "screen"),
        entry("📻", "radio", EmojiCategory.OBJECTS, "radio", "audio"),
        entry("⏰", "alarm clock", EmojiCategory.OBJECTS, "clock", "alarm", "time"),
        entry("⏳", "hourglass not done", EmojiCategory.OBJECTS, "waiting", "timer", "loading"),
        entry("🔋", "battery", EmojiCategory.OBJECTS, "power", "charge"),
        entry("💡", "light bulb", EmojiCategory.OBJECTS, "idea", "light", "bright"),
        entry("🔦", "flashlight", EmojiCategory.OBJECTS, "light", "torch"),
        entry("📖", "open book", EmojiCategory.OBJECTS, "book", "read", "docs"),
        entry("📚", "books", EmojiCategory.OBJECTS, "library", "study", "books"),
        entry("📝", "memo", EmojiCategory.OBJECTS, "note", "write", "edit"),
        entry("📁", "file folder", EmojiCategory.OBJECTS, "folder", "files"),
        entry("📅", "calendar", EmojiCategory.OBJECTS, "date", "schedule"),
        entry("📌", "pushpin", EmojiCategory.OBJECTS, "pin", "important"),
        entry("📎", "paperclip", EmojiCategory.OBJECTS, "attach", "clip"),
        entry("✂️", "scissors", EmojiCategory.OBJECTS, "cut", "trim"),
        entry("🔒", "locked", EmojiCategory.OBJECTS, "lock", "private", "secure", "encrypt"),
        entry("🔓", "unlocked", EmojiCategory.OBJECTS, "unlock", "open"),
        entry("🔑", "key", EmojiCategory.OBJECTS, "key", "password", "secret", "access"),
        entry("🗝️", "old key", EmojiCategory.OBJECTS, "key", "secret"),
        entry("🔨", "hammer", EmojiCategory.OBJECTS, "build", "tool"),
        entry("🛠️", "hammer and wrench", EmojiCategory.OBJECTS, "tools", "fix", "build"),
        entry("⚙️", "gear", EmojiCategory.OBJECTS, "settings", "config", "gear"),
        entry("🔗", "link", EmojiCategory.OBJECTS, "url", "chain", "link"),
        entry("🧪", "test tube", EmojiCategory.OBJECTS, "test", "experiment", "lab"),
        entry("🔬", "microscope", EmojiCategory.OBJECTS, "science", "inspect"),
        entry("🔭", "telescope", EmojiCategory.OBJECTS, "explore", "space"),
        entry("📡", "satellite antenna", EmojiCategory.OBJECTS, "relay", "signal", "broadcast"),
        entry("📢", "loudspeaker", EmojiCategory.OBJECTS, "announce", "megaphone"),
        entry("🔔", "bell", EmojiCategory.OBJECTS, "notification", "alert", "ring"),
        entry("🔕", "bell with slash", EmojiCategory.OBJECTS, "mute", "silent"),
        entry("💰", "money bag", EmojiCategory.OBJECTS, "money", "cash", "rich"),
        entry("💎", "gem stone", EmojiCategory.OBJECTS, "diamond", "gem", "valuable"),
        entry("✉️", "envelope", EmojiCategory.OBJECTS, "mail", "message", "email"),
        entry("📦", "package", EmojiCategory.OBJECTS, "box", "delivery", "ship"),

        // Symbols
        entry("❤️", "red heart", EmojiCategory.SYMBOLS, "love", "heart", "like"),
        entry("🧡", "orange heart", EmojiCategory.SYMBOLS, "heart", "orange"),
        entry("💛", "yellow heart", EmojiCategory.SYMBOLS, "heart", "yellow"),
        entry("💚", "green heart", EmojiCategory.SYMBOLS, "heart", "green"),
        entry("💙", "blue heart", EmojiCategory.SYMBOLS, "heart", "blue"),
        entry("💜", "purple heart", EmojiCategory.SYMBOLS, "heart", "purple", "nostr"),
        entry("🖤", "black heart", EmojiCategory.SYMBOLS, "heart", "black"),
        entry("🤍", "white heart", EmojiCategory.SYMBOLS, "heart", "white"),
        entry("💔", "broken heart", EmojiCategory.SYMBOLS, "heartbreak", "sad"),
        entry("❤️‍🔥", "heart on fire", EmojiCategory.SYMBOLS, "passion", "love", "fire"),
        entry("💯", "hundred points", EmojiCategory.SYMBOLS, "100", "perfect", "agree", "facts"),
        entry("💥", "collision", EmojiCategory.SYMBOLS, "boom", "bang", "impact"),
        entry("💫", "dizzy", EmojiCategory.SYMBOLS, "star", "sparkle"),
        entry("💬", "speech balloon", EmojiCategory.SYMBOLS, "chat", "comment", "talk"),
        entry("💭", "thought balloon", EmojiCategory.SYMBOLS, "think", "thought"),
        entry("✅", "check mark button", EmojiCategory.SYMBOLS, "done", "yes", "check", "verified", "ok"),
        entry("☑️", "check box with check", EmojiCategory.SYMBOLS, "check", "done"),
        entry("❌", "cross mark", EmojiCategory.SYMBOLS, "no", "wrong", "cancel", "fail"),
        entry("⚠️", "warning", EmojiCategory.SYMBOLS, "alert", "caution", "warn"),
        entry("🚫", "prohibited", EmojiCategory.SYMBOLS, "no", "ban", "stop", "forbidden"),
        entry("❓", "red question mark", EmojiCategory.SYMBOLS, "question", "what", "why"),
        entry("❗", "red exclamation mark", EmojiCategory.SYMBOLS, "alert", "important", "wow"),
        entry("♻️", "recycling symbol", EmojiCategory.SYMBOLS, "recycle", "refresh", "restart"),
        entry("🔄", "counterclockwise arrows button", EmojiCategory.SYMBOLS, "refresh", "sync", "reload"),
        entry("➕", "plus", EmojiCategory.SYMBOLS, "add", "plus"),
        entry("➖", "minus", EmojiCategory.SYMBOLS, "subtract", "minus"),
        entry("♾️", "infinity", EmojiCategory.SYMBOLS, "forever", "infinite"),
        entry("🔴", "red circle", EmojiCategory.SYMBOLS, "red", "dot", "live"),
        entry("🟠", "orange circle", EmojiCategory.SYMBOLS, "orange", "dot"),
        entry("🟡", "yellow circle", EmojiCategory.SYMBOLS, "yellow", "dot"),
        entry("🟢", "green circle", EmojiCategory.SYMBOLS, "green", "online", "go"),
        entry("🔵", "blue circle", EmojiCategory.SYMBOLS, "blue", "dot"),
        entry("🟣", "purple circle", EmojiCategory.SYMBOLS, "purple", "dot"),
        entry("⚫", "black circle", EmojiCategory.SYMBOLS, "black", "dot"),
        entry("⚪", "white circle", EmojiCategory.SYMBOLS, "white", "dot"),
        entry("🚩", "triangular flag", EmojiCategory.SYMBOLS, "flag", "warning", "red flag"),
        entry("🏁", "chequered flag", EmojiCategory.SYMBOLS, "finish", "race", "done"),

        // Flags
        entry("🏳️", "white flag", EmojiCategory.FLAGS, "surrender", "peace"),
        entry("🏴", "black flag", EmojiCategory.FLAGS, "pirate", "black"),
        entry("🏴‍☠️", "pirate flag", EmojiCategory.FLAGS, "pirate", "jolly roger"),
        entry("🇺🇸", "flag: United States", EmojiCategory.FLAGS, "usa", "us", "america"),
        entry("🇬🇧", "flag: United Kingdom", EmojiCategory.FLAGS, "uk", "britain"),
        entry("🇨🇦", "flag: Canada", EmojiCategory.FLAGS, "canada", "ca"),
        entry("🇿🇦", "flag: South Africa", EmojiCategory.FLAGS, "south africa", "za"),
        entry("🇳🇬", "flag: Nigeria", EmojiCategory.FLAGS, "nigeria", "ng"),
        entry("🇰🇪", "flag: Kenya", EmojiCategory.FLAGS, "kenya", "ke"),
        entry("🇬🇭", "flag: Ghana", EmojiCategory.FLAGS, "ghana", "gh"),
        entry("🇪🇬", "flag: Egypt", EmojiCategory.FLAGS, "egypt", "eg", "giza"),
        entry("🇩🇪", "flag: Germany", EmojiCategory.FLAGS, "germany", "de"),
        entry("🇫🇷", "flag: France", EmojiCategory.FLAGS, "france", "fr"),
        entry("🇪🇸", "flag: Spain", EmojiCategory.FLAGS, "spain", "es"),
        entry("🇮🇹", "flag: Italy", EmojiCategory.FLAGS, "italy", "it"),
        entry("🇵🇹", "flag: Portugal", EmojiCategory.FLAGS, "portugal", "pt"),
        entry("🇨🇭", "flag: Switzerland", EmojiCategory.FLAGS, "switzerland", "ch"),
        entry("🇧🇷", "flag: Brazil", EmojiCategory.FLAGS, "brazil", "br"),
        entry("🇲🇽", "flag: Mexico", EmojiCategory.FLAGS, "mexico", "mx"),
        entry("🇦🇷", "flag: Argentina", EmojiCategory.FLAGS, "argentina", "ar"),
        entry("🇸🇻", "flag: El Salvador", EmojiCategory.FLAGS, "el salvador", "sv"),
        entry("🇯🇵", "flag: Japan", EmojiCategory.FLAGS, "japan", "jp"),
        entry("🇰🇷", "flag: South Korea", EmojiCategory.FLAGS, "korea", "kr"),
        entry("🇮🇳", "flag: India", EmojiCategory.FLAGS, "india", "in"),
        entry("🇦🇺", "flag: Australia", EmojiCategory.FLAGS, "australia", "au"),
        entry("🇳🇿", "flag: New Zealand", EmojiCategory.FLAGS, "new zealand", "nz"),
        entry("🇦🇪", "flag: United Arab Emirates", EmojiCategory.FLAGS, "uae", "dubai"),
        entry("🇹🇷", "flag: Turkey", EmojiCategory.FLAGS, "turkey", "tr"),
    )

    private val byKey: Map<String, EmojiEntry> by lazy {
        val map = LinkedHashMap<String, EmojiEntry>(ALL.size)
        for (item in ALL) {
            val key = ChatReactions.emojiKey(item.emoji)
            if (key !in map) {
                map[key] = item
            }
        }
        map
    }

    private val browseCategories: List<EmojiCategory> = EmojiCategory.entries.filter { it != EmojiCategory.RECENT }

    /**
     * Browse sections: [EmojiCategory.RECENT] first when [recents] is non-empty, followed by each
     * populated standard Unicode category.
     */
    fun browseSections(recents: List<String>): List<EmojiSection> {
        val byCategory = ALL.groupBy { it.category }
        return buildList {
            val cleanedRecents = recents.filter { it.isNotBlank() }
            if (cleanedRecents.isNotEmpty()) {
                add(EmojiSection(EmojiCategory.RECENT, cleanedRecents))
            }
            for (category in browseCategories) {
                val entries = byCategory[category].orEmpty()
                if (entries.isNotEmpty()) {
                    add(EmojiSection(category, entries.map { it.emoji }.distinctBy { ChatReactions.emojiKey(it) }))
                }
            }
        }
    }

    /** Ranked search across names and keywords. Empty/blank queries return an empty list. */
    fun search(
        query: String,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<EmojiEntry> {
        if (limit <= 0) return emptyList()
        val normalizedQuery = query.trim().lowercase()
        if (normalizedQuery.isEmpty()) return emptyList()
        return ALL
            .asSequence()
            .mapIndexedNotNull { index, entry ->
                entry.matchRank(normalizedQuery)?.let { rank -> Triple(rank, index, entry) }
            }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }
            .distinctBy { ChatReactions.emojiKey(it.emoji) }
            .take(limit)
            .toList()
    }

    /** Active `:shortcode` token right before [cursor], or null if none (avoids matching `https://` URLs). */
    data class ShortcodeQuery(
        val startIndex: Int,
        val endIndexExclusive: Int,
        val query: String,
    )

    private fun isShortcodeChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '+' || ch == '-'

    fun activeShortcodeQuery(
        text: CharSequence,
        cursor: Int,
    ): ShortcodeQuery? {
        if (cursor < 3 || cursor > text.length) return null
        var i = cursor - 1
        while (i >= 0) {
            val ch = text[i]
            if (ch == ':') {
                val len = cursor - i - 1
                if (len !in 2..32) return null
                val beforeOk = i == 0 || text[i - 1].isWhitespace()
                if (!beforeOk) return null
                val query = text.subSequence(i + 1, cursor).toString()
                var endIndex = cursor
                while (endIndex < text.length && endIndex - i - 1 < 32 && isShortcodeChar(text[endIndex])) {
                    endIndex++
                }
                if (endIndex < text.length && text[endIndex] == ':') {
                    endIndex++
                }
                return ShortcodeQuery(
                    startIndex = i,
                    endIndexExclusive = endIndex,
                    query = query,
                )
            }
            if (!isShortcodeChar(ch)) return null
            i--
        }
        return null
    }

    /** Matches `:shortcode` queries in the composer, preferring exact keyword/slug matches. */
    fun searchShortcodes(
        query: String,
        limit: Int = 8,
    ): List<EmojiEntry> {
        val normalized = query.trim().lowercase()
        if (normalized.length < 2 || limit <= 0) return emptyList()
        val spaced = normalized.replace('_', ' ').replace('-', ' ')
        return if (spaced == normalized) {
            search(normalized, limit)
        } else {
            (search(normalized, limit) + search(spaced, limit))
                .distinctBy { ChatReactions.emojiKey(it.emoji) }
                .take(limit)
        }
    }

    /** Groups ranked search results into their category sections. */
    fun searchSections(
        query: String,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<EmojiSection> {
        val matches = search(query, limit)
        if (matches.isEmpty()) return emptyList()
        return matches
            .groupBy { it.category }
            .entries
            .sortedBy { it.key.ordinal }
            .map { (category, entries) -> EmojiSection(category, entries.map { it.emoji }) }
    }

    /** Human-readable accessibility label for [emoji], falling back to the glyph itself. */
    fun labelFor(emoji: String): String =
        byKey[ChatReactions.emojiKey(emoji)]?.name ?: emoji
}
