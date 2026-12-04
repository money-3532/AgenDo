/**
 * 取数层门面：页面与组件只依赖这里暴露的函数。
 *
 * - mock（默认）：本地静态数据，不发真实请求
 * - http：严格按 docs/api/Agendo_Backend_API.md 调后端
 *
 * 切换方式：构建时设置 VITE_API_MODE=http。
 */
import { apiMode } from './http'
import * as mockImpl from './impl/mock'
import * as httpImpl from './impl/http'

const impl = apiMode === 'http' ? httpImpl : mockImpl

/** 会话 */
export const login = (payload) => impl.login(payload)
export const fetchSession = () => impl.fetchSession()
export const logout = () => impl.logout()

/** 日程 / 待办 / 笔记聚合读取 */
export const getCalendar = (params) => impl.getCalendar(params)
export const getEntry = (id, type) => impl.getEntry(id, type)
export const getRelatedEntries = (id, type) => impl.getRelatedEntries(id, type)

/** 写入：都要求传入 type 与 revision */
export const createEntry = (payload) => impl.createEntry(payload)
export const updateEntry = (id, patch) => impl.updateEntry(id, patch)
export const deleteEntry = (id, type) => impl.deleteEntry(id, type)

/** 关联与导入 */
export const setEntryRelatedRefs = (id, refs, type) => impl.setEntryRelatedRefs(id, refs, type)
export const importToCalendar = (id, dateKey) => impl.importToCalendar(id, dateKey)
export const removeFromCalendar = (id, dateKey) => impl.removeFromCalendar(id, dateKey)
export const importToTodos = (id) => impl.importToTodos(id)
export const removeFromTodos = (id) => impl.removeFromTodos(id)

/** 工作区 */
export const getSidebarSummary = () => impl.getSidebarSummary()
export const getWorkspaceMeta = () => impl.getWorkspaceMeta()
export const getTodos = (params) => impl.getTodos(params)
export const toggleTodo = (entryId, completed, revision) => impl.toggleTodo(entryId, completed, revision)
export const importTasksToList = (payload) => impl.importTasksToList(payload)

/** 笔记块 */
export const getNotes = () => impl.getNotes()
export const updateNoteBlock = (payload) => impl.updateNoteBlock(payload)
export const addNoteBlock = (payload) => impl.addNoteBlock(payload)
export const deleteNoteBlock = (id) => impl.deleteNoteBlock(id)

/** AI 面板 */
export const getAiTask = (id) => impl.getAiTask(id)
export const getAiAssistant = () => impl.getAiAssistant()
