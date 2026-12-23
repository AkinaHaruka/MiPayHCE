#pragma once

#include <stddef.h>
#include <stdint.h>

namespace mipayhce::nci {

// NCI Listen-A configuration parameter IDs
constexpr uint8_t NFC_PMID_LA_NFCID1 = 0x33;
constexpr uint8_t NFC_PMID_LI_A_RATS_TB1 = 0x58;
constexpr uint8_t NFC_PMID_LA_HIST_BY = 0x59;
constexpr uint8_t NFC_PMID_LI_A_RATS_TC1 = 0x5C;

// Android default Listen-A RATS parameters used when restoring defaults
constexpr uint8_t kDefaultRatsTb1 = 0x41;
constexpr uint8_t kDefaultRatsTc1 = 0x00;

// ISO 14443-4 ATS payload bounds (starting at T0, excluding TL length byte)
constexpr size_t kZeroHeaderAtsPrefixBytes = 4;  // Fixed 00 00 00 00 placeholder header
constexpr size_t kMaxAtsHistoricalBytes = 15;
constexpr size_t kMaxAtsPayloadBytes = 19;  // T0 + TA1 + TB1 + TC1 + 15 historical bytes

}  // namespace mipayhce::nci
