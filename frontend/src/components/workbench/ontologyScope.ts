export const relatedTypes = [
  { code: 'Project', name: '项目', hint: '项目归属与站点清单' },
  { code: 'Site', name: '站点', hint: '站点业务类型、挂载设备' },
  { code: 'Device', name: '设备', hint: '包含备电、油机等子类' },
  { code: 'BackupPower', name: '备电设备', hint: '按备电设备类型查询' },
]

export function scopeWarning(objectTypes: string[]) {
  const types = new Set(objectTypes)
  if (!types.size) return '至少选择一种本体对象。'
  if (!types.has('Site') && types.has('Project') && (types.has('Device') || types.has('BackupPower'))) {
    return '查询项目和设备的关联需要同时选择站点。'
  }
  return ''
}
