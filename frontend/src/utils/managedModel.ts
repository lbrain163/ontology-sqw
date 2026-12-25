import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { http } from './http'

/** null 表示暂未取得配置，空串表示沿用自托管模型。模型授权只由服务端确定。 */
export function useManagedModel() {
  const managedModel = ref<string | null>(null)
  async function loadModel() {
    try {
      const stats = await http.get('/api/qa/stats')
      if (!stats) throw new Error()
      managedModel.value = stats.managedQa ? stats.managedModel || 'DeepSeek-Flash' : ''
    } catch {
      managedModel.value = null
      ElMessage.warning('未能读取模型设置，请刷新页面后重试')
    }
  }
  onMounted(loadModel)
  return { managedModel, loadModel }
}
