package com.example.wallet.chain

/**
 * Estimated yearly voter reward, percent. Each day (28800 blocks) the vote reward is shared by votes among the top 127,
 * each of the top 27 also gets an equal share of the block reward, and the representative keeps its brokerage.
 * [rank] starts at 0; [votes] are whole TRX; pays are in sun per block.
 */
fun tronApr(rank: Int, votes: Long, totalVotes: Long, blockPaySun: Long, votePaySun: Long, brokerage: Int): Double? {
    if (rank !in 0..126 || votes <= 0 || totalVotes < votes || brokerage !in 0..100) return null
    val byVotes = votePaySun * 28_800.0 * votes / totalVotes
    val byBlocks = if (rank < 27) blockPaySun * 28_800.0 / 27 else 0.0
    return (byVotes + byBlocks) / 1e6 * (100 - brokerage) / 100 / votes * 365 * 100
}
