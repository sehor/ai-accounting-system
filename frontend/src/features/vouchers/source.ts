export function isSourceVoucher(voucher?: { sourceType?: string | null } | null): boolean {
  return Boolean(voucher?.sourceType?.trim())
}

export function voucherSourceLabel(sourceType?: string | null): string {
  const normalized = sourceType?.trim()
  if (!normalized) return ''
  switch (normalized) {
    case 'FIXED_ASSET':
      return '固定资产'
    case 'FIXED_ASSET_DEPRECIATION':
      return '固定资产折旧'
    case 'FIXED_ASSET_DISPOSAL':
      return '固定资产处置'
    case 'PERIOD_CLOSING':
      return '期末结转'
    case 'DOCUMENT':
      return '业务单据'
    default:
      return normalized
  }
}

export function isVoucherDeletable(
  voucher: { periodId: string; sourceType?: string | null },
  periods?: Array<{ id: string; status: string }>,
): boolean {
  if (isSourceVoucher(voucher)) return false
  return Boolean(periods?.some((period) => period.id === voucher.periodId && period.status === 'OPEN'))
}
