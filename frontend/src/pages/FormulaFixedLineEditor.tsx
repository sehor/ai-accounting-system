import { Input, Table, Tag, Typography } from 'antd'
import type { TableProps } from 'antd'
import { FormulaExpressionEditor } from './FormulaExpressionEditor'
import { allLines, expressionToJson, referenceLabel } from '../features/reportFormulas/types'
import type { FormulaDefinition, FormulaLine, Account } from '../features/reportFormulas/types'
import type { components } from '../api/generated'

type CashFlowItem = components['schemas']['LedgerCashFlowItem']

interface Props {
  definition: FormulaDefinition
  onLineChange: (lineKey: string, patch: { name?: string; expression?: FormulaLine['expression'] }) => void
  accounts: Account[]
  cashFlowItems?: CashFlowItem[]
  balanceSheet: boolean
  cashFlow?: boolean
  readOnly: boolean
}

export function FormulaFixedLineEditor({ definition, onLineChange, accounts, cashFlowItems = [], balanceSheet, cashFlow = false, readOnly }: Props) {
  const lines = allLines(definition)
  const formulaText = (value: FormulaLine['expression']) => {
    if (!value) return '—'
    if (value.type === 'LINEAR_COMBINATION') {
      return value.components.map(({ lineKey, factor }, index) => {
        const target = lines.find((line) => line.key === lineKey)
        const sign = factor < 0 ? '− ' : index ? '+ ' : ''
        return sign + (target ? `第 ${target.lineNo} 行` : lineKey)
      }).join(' ') || '—'
    }
    if (value.type === 'CASH_FLOW_ITEM_AMOUNT') {
      const direction = { INFLOW: '流入', OUTFLOW: '流出', NET: '净额' }[value.direction]
      return [direction, ...value.itemCodes, ...value.cashAccounts.map((ref) => referenceLabel(ref, accounts))].join(' · ')
    }
    const basis = value.basis === 'OPENING' ? '期初余额' : value.basis === 'CLOSING' ? '期末余额'
      : value.operation === 'ACCOUNT_ACTIVITY' ? '发生额' : '余额'
    return [`${value.side === 'CREDIT' ? '贷方' : '借方'}${basis}`, ...value.accounts.map((ref) => referenceLabel(ref, accounts))].join(' · ')
  }
  const previous = (lineKey: string) => allLines(definition)
    .filter((line) => line.key !== lineKey)
    .slice(0, allLines(definition).findIndex((line) => line.key === lineKey))
    .map((line) => ({ key: line.key, name: line.name }))
  const columns: TableProps<FormulaLine>['columns'] = [
    { title: '行次', dataIndex: 'lineNo', width: 64, render: (value: number) => value || '' },
    { title: '项目', dataIndex: 'name', width: 220, render: (value: string, line: FormulaLine) =>
      <Input
        aria-label={`第 ${line.lineNo} 行项目名称`}
        value={value}
        disabled={readOnly || line.rowType === 'SECTION'}
        maxLength={200}
        onChange={(event) => onLineChange(line.key, { name: event.target.value })}
      /> },
    { title: '类型', dataIndex: 'rowType', width: 100, render: (value: string) => <Tag bordered={false}>{({ SECTION: '分组', DETAIL: '明细', TOTAL: '合计', SUBTOTAL: '小计' } as Record<string, string>)[value] || value}</Tag> },
    { title: '取数公式', render: (_, line: FormulaLine) =>
      readOnly ? formulaText(line.expression) : <FormulaExpressionEditor
        value={line.expression}
        onChange={(expression) => onLineChange(line.key, { expression: expressionToJson(expression) as never })}
        accounts={accounts}
        cashFlowItems={cashFlowItems}
        previousLines={previous(line.key)}
        balanceSheet={balanceSheet}
        cashFlow={cashFlow}
        aria-label={`第 ${line.lineNo} 行取数公式`}
      /> },
  ]
  return <Table<FormulaLine>
    rowKey="key"
    size="small"
    dataSource={allLines(definition)}
    columns={columns}
    pagination={false}
    className={readOnly ? 'financial-table formula-reading' : 'financial-table'}
    scroll={readOnly ? undefined : { x: 1100 }}
    rowClassName={(line) => line.rowType === 'SECTION' ? 'formula-section' : ''}
    locale={{ emptyText: <Typography.Text type="secondary">暂无行</Typography.Text> }}
  />
}
