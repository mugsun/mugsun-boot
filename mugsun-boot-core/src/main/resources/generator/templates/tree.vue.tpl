<!-- #(functionName) 管理页（代码生成产物·树表·懒加载：展开时按节点取子级，大树不全量拉取） -->
<template>
  <div class="art-full-height">
    <ElCard class="art-table-card">
      <div style="margin-bottom: 12px">
        <ElButton data-gate-action="create" type="primary" @click="openAdd()" v-ripple>新增</ElButton>
      </div>
      <ElTable
        :data="treeData"
        row-key="id"
        border
        lazy
        :load="loadChildren"
        :tree-props="{ children: 'children', hasChildren: 'hasChildren' }"
        v-loading="loading"
      >
#for(col : listColumns)
        <ElTableColumn prop="#(col.prop)" label="#(col.label)" min-width="160" show-overflow-tooltip />
#end
        <ElTableColumn label="操作" width="220" :fixed="fixedRight">
          <template v-slot:default="{ row }">
            <ElButton data-gate-action="create" link type="primary" size="small" @click="openAdd(row)">新增子</ElButton>
            <ElButton data-gate-action="edit" link type="primary" size="small" @click="openEdit(row)">编辑</ElButton>
            <ElButton data-gate-action="delete" link type="danger" size="small" @click="remove(row)">删除</ElButton>
          </template>
        </ElTableColumn>
      </ElTable>
      <ElDialog
        v-model="dialogVisible"
        :title="currentRow.id ? '编辑' : '新增'"
        width="min(520px, 94vw)"
        align-center
        destroy-on-close
        :close-on-click-modal="false"
      >
        <ElForm :model="currentRow" label-width="100px">
#for(col : formColumns)
          <ElFormItem label="#(col.label)">
            #(col.control)
          </ElFormItem>
#end
        </ElForm>
        <template v-slot:footer>
          <ElButton data-gate-ignore="shell" @click="dialogVisible = false">取消</ElButton>
          <ElButton data-gate-action="edit" type="primary" @click="submit">提交</ElButton>
        </template>
      </ElDialog>
    </ElCard>
  </div>
</template>

<script setup lang="ts">
  import { computed, onDeactivated, onMounted, ref } from 'vue'
  import { useWindowSize } from '@vueuse/core'
  import { #(elImports) } from 'element-plus'
#if(dictCodes.size() > 0)
  import { useDict } from '@/hooks/core/useDict'
#end
  import { fetch#(entityName)Tree, fetchSave#(entityName), fetchRemove#(entityName) } from '@/api/#(module)/#(businessKebab)'

  defineOptions({ name: '#(entityName)' })
#if(dictCodes.size() > 0)

  const { #(dictVars) } = useDict(#(dictArgs))
#end

  const { width: viewportWidth } = useWindowSize()
  const fixedRight = computed(() => (viewportWidth.value >= 768 ? 'right' : false))
  const treeData = ref<any[]>([])
  const loading = ref(false)
  const dialogVisible = ref(false)
  const currentRow = ref<any>({})

  // 根节点（parentId 空由后端按 0 处理）
  const loadTree = async (): Promise<void> => {
    loading.value = true
    try {
      treeData.value = ((await fetch#(entityName)Tree()) as any[]) || []
    } catch {
      /* http 拦截器已弹错 */
    } finally {
      loading.value = false
    }
  }

  // 懒加载：展开某节点时才取其直接子级（el-table load 回调）
  const loadChildren = async (
    row: any,
    _treeNode: unknown,
    resolve: (data: any[]) => void
  ): Promise<void> => {
    try {
      resolve(((await fetch#(entityName)Tree(row.id)) as any[]) || [])
    } catch {
      resolve([])
    }
  }

  const openAdd = (parent?: any): void => {
    currentRow.value = { parentId: parent ? parent.id : 0 }
    dialogVisible.value = true
  }

  const openEdit = (row: any): void => {
    currentRow.value = { ...row, children: undefined }
    dialogVisible.value = true
  }

  const submit = async (): Promise<void> => {
    try {
      await fetchSave#(entityName)(currentRow.value)
      ElMessage.success('操作成功')
      dialogVisible.value = false
      // 重载根节点（已展开子级在重新展开时按需再取）
      await loadTree()
    } catch {
      /* http 拦截器已弹错 */
    }
  }

  const remove = async (row: any): Promise<void> => {
    try {
      await ElMessageBox.confirm('确认删除该节点？', '提示', { type: 'warning' })
    } catch {
      return
    }
    try {
      await fetchRemove#(entityName)([row.id])
      ElMessage.success('删除成功')
      await loadTree()
    } catch {
      /* http 拦截器已弹错 */
    }
  }

  onMounted(loadTree)
  onDeactivated(() => {
    dialogVisible.value = false
    ElMessageBox.close()
  })
</script>
