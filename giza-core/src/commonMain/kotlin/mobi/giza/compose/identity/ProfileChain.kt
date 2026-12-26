package mobi.giza.compose.identity

import fr.acinq.bitcoin.Chain

/**
 * The chain a profile's preference files are filed under: mainnet, always.
 *
 * It was `NodeParamsManager.chain`, which was a constant, `Chain.Mainnet`, so every
 * profile on every device has its files under it. Giza runs no node any more
 * (docs/giza-wallet-removal.md), and this is the one thing the node's chain still
 * decides. It must not move: another chain would be a fresh set of empty preference
 * files for every profile.
 */
val PROFILE_CHAIN: Chain = Chain.Mainnet
