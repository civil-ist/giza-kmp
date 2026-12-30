package mobi.giza.compose.managers

/**
 * One group state blob, written by the engine the app shipped before it moved to
 * marmot-kmp, with the two facts a test needs in order to know it is still that blob.
 *
 * It sits here rather than inside the test that first used it because two tests now
 * depend on these bytes being *old* ones: [MlsGroupStateCompatibilityTest], which
 * decodes them with mls-kmp, and `ShippedProfileUpgradeJvmTest`, which puts them in a
 * v36 database and opens that database with this branch. A blob copied into two files
 * can be regenerated in one of them, and the copy that was left alone would then be
 * the only evidence, with nothing on either saying which was which.
 *
 * Regenerate with the project in docs/tools/old-state-blob, whose only dependency is
 * `com.vitorpamplona.quartz:quartz:1.15.2` -- never with the engine the app now
 * ships, which would leave every test over it passing and measuring nothing.
 *
 * docs/marmot-kmp.md, Phases 4 and 9.
 */
internal object OldEngineBlob {
    /** What quartz 1.15.2's `MlsGroupState.STATE_VERSION` was. */
    const val STATE_VERSION = 4

    /** The `nostr_group_id` in the fixture's MIP-01 extension, and the room's id. */
    const val ROOM_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    /**
     * `MlsGroup.create(identity, null, listOf(MarmotGroupData.bootstrap(...).toExtension()))`
     * under quartz 1.15.2, saved and TLS-encoded: a legacy MIP-01 group at epoch 0,
     * which is the shape every room in the wild started as.
     */
    const val HEX =
        "00040001000120c3c9d291c98d1f3f01dabcdcf2abf99980ae06e9631539e4f7e5b547ad2c03dc000000000000000020b675" +
        "ae4d9e4062d1dafbf3d3b4dc67e98063def6dbda2008f60573c200ae6d5b0040a600030902f2ee02000a020001f2ee409600" +
        "02aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa07466978747572652d41206c6567616379" +
        "204d49502d303120726f6f6d207772697474656e2062792071756172747a20312e31352e322000749390d99f65603651fbf8" +
        "baf7071ad63ee5660984958d1dd7a5821c92b52a18177773733a2f2f72656c61792e6578616d706c652e636f6d0000000040" +
        "cc40ca010120b9da1a21fffe43be2a5e2b83eddc853f71f6b57fae67e017be8dbfb1778ce95f209b4ebc94792d7360f4017d" +
        "45cbd845e5f488e4962754239af9d48de50ea5224900012000749390d99f65603651fbf8baf7071ad63ee5660984958d1dd7" +
        "a5821c92b52a02000102000102f2ee02000a02000101000000006afe12c0000000006b6cd0c0004040ca7ad7d4a33a7cbde1" +
        "34f8225938ea6a1e65cd06379b71abb00ab48fe17935712db23a56630d92c7c54cea6a3eb62326a3228e7464820518e9cda1" +
        "923d50a80000000000209e5c0c64ef40fead8259db9426c4af2bec91f750c5a0b6c767ccc431cf6e2c412087f4d7255d2a51" +
        "26cb5c0a8d794a335f0d0032e66555546904405be0f216b371208ae2411f07faac6dae2f701e5c6e8a7e36255f7dc91565e5" +
        "faaf58b74905b80d2041e6e1452c80b6d6ed44e1a3d320478af46daa55a05e4b5edf833b28219d4730200e4f86c223b2113e" +
        "0691b2094155e2623fdf6030e08f293cd05da34122c62b5420337d8cf084bab81304c588ebbb8309571165cd0f1b6ddfdfbd" +
        "bd0a0d7df7998c20528a63ffcf11b677324646bfb478b89a896cc40105e5ff91b9d23a9a1e4d4fba2096d23998acca0e6575" +
        "649594539dee4101ddd9a5e9e9d9995db290eabae7878e204888d7a4c9cacfedec6299d6a503055615e5824cc09e90ffe865" +
        "cbd497310b1320c25e0955cf5a866ae44b5f698569fa427455e4a74187f69b4fc9d3e4badceaea2052371f31ed9069072037" +
        "b2ea4ea312f34adb27601ece5a6fee2968fb8656e9522074a9d547eaf3b009f58a0b647cbee2947800db888f4e9fa3d9c9ad" +
        "d7460d03de2074a9d547eaf3b009f58a0b647cbee2947800db888f4e9fa3d9c9add7460d03de4040331d4cde98587d393b9b" +
        "d906ad826fd40e0ec3bd33e023aac8c223bd7c6cba859b4ebc94792d7360f4017d45cbd845e5f488e4962754239af9d48de5" +
        "0ea5224920df018d4154497d07c9363f4ada26d4a68d0eb7f77ccd837ccb6540b76148571700200e4f86c223b2113e0691b2" +
        "094155e2623fdf6030e08f293cd05da34122c62b54000000000000000000000000"

    /** The first two bytes of [HEX], which are the state version. */
    fun stateVersionOf(bytes: ByteArray): Int = (bytes[0].toInt() and 0xff shl 8) or (bytes[1].toInt() and 0xff)

    /** What quartz 1.14.0's `MlsGroupState.STATE_VERSION` was: what every installed Mantra wrote. */
    const val MANTRA_STATE_VERSION = 2

    /**
     * Mantra's own: `MlsGroup.create(identity, initialExtensions = listOf(MarmotGroupData.bootstrap(...)))`
     * under quartz 1.14.0, the way `createMlsDirectMessageChatRoom` made a room before
     * docs/giza-to-mantra.md's Phase 1, saved and TLS-encoded at version 2. Made by
     * Mantra's docs/tools/old-state-blob-v2 (claude/giza-kmp-integration-plan-9ddbe1), whose
     * README carries the run; never regenerate it with
     * the new engine. Same room id as [HEX].
     */
    const val MANTRA_HEX =
        "00020001000120290ffe86fa4f6db393af55764a495e83fd73b13a525fe59f03644e8885dd3b20000000000000000020" +
            "5c76fd150be18386b9d8b367d5c208ebe11db515951f2c8870a4f5460f1fbbc800407200030902f2ee02000a020001f2" +
            "ee40620002aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa000020b59bed0255c6e749" +
            "11a4a5560718bd297fd6dc46313ba6655994b1259c0a100418177773733a2f2f72656c61792e6578616d706c652e636f" +
            "6d0000000040cc40ca010120dc0a96c3e2d0323015805aae558f3d2ce0601a725a530c1e1f7337da702f567120851cc9" +
            "91bb8cdc70c66ddaae805fe20911c55f7be765f346ffb6b7dd187b08a8000120b59bed0255c6e74911a4a5560718bd29" +
            "7fd6dc46313ba6655994b1259c0a100402000102000102f2ee02000a0200010100000000000000007fffffffffffffff" +
            "004040b097780859d7c172b771fd08eab432db8bd12ebf95bca58f1e5d0c6530bd362ca6df05bc5d33921cc403e1fd57" +
            "1bb3ec6c40ba76376bae7d5d95843e1736aa060000000020d009e148a79d9ae8e85f6effd1109c90c33ae094671391a1" +
            "be3e2fa6c398ef022091377076a930fcf77c925d8125ec5acca608899e18b2b030ed6da79ceabf9e59204f1069d02578" +
            "b1426a1351ed2294ccdf7c6d3864a80b40ad5964a24da0a641dc20e44d0aedb1a26da1128b3fe44977baf30671ac58da" +
            "084043a01c72a201c865cc20af05c706a58df2385dcb4bf26f49d8ba3842737fbd04efc778b38aeb8c85f374209f34d8" +
            "0b9971c92011bb6b05e1fb15ead2a724ed198178e9cd52e96797e65f3220c33e258f16f52a5f6938f2c99e0ee8a594fc" +
            "37766e01bafd698dde50269760bc20557bd27a43c211dc27714c02736ce58fb698ba735df27fe61b530d9ed21b51e820" +
            "604e76097a017ca97ea9dce8611bc85452740a01f9dab6e7888b77e4027d3da020641d40cb56b6335ec4d4d04c1fe679" +
            "1c33c331242155789e2db4bceaaca0563d204c162e80b286dfd977f85e5d18519762bba14860f43c9b288c6c074818fd" +
            "78fd20e27ce13d8813d503b693660b7468b52a4a5a9885e19dbcfee46bde09cb1ce5ea20e27ce13d8813d503b693660b" +
            "7468b52a4a5a9885e19dbcfee46bde09cb1ce5ea404054404302f936b4ac4f3e77c6b92a10d3c0e4654eee054fc5e92f" +
            "557f189d75df851cc991bb8cdc70c66ddaae805fe20911c55f7be765f346ffb6b7dd187b08a8208b601624109efd51fc" +
            "61d004d0c2e1be8756974a427f6a70d5454df3f294657d0020af05c706a58df2385dcb4bf26f49d8ba3842737fbd04ef" +
            "c778b38aeb8c85f37400000000"
}
