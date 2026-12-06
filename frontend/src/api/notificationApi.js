import http, { accessIdentityHeaders } from './index'

export const notificationApi = {
  list(limit = 20) {
    return http.get('/notifications/inbox', {
      params: { limit },
      headers: accessIdentityHeaders()
    })
  },
  unreadCount() {
    return http.get('/notifications/inbox/unread-count', {
      headers: accessIdentityHeaders()
    })
  },
  markRead(id) {
    return http.post(`/notifications/inbox/${id}/read`, null, {
      headers: accessIdentityHeaders()
    })
  },
  markAllRead() {
    return http.post('/notifications/inbox/read-all', null, {
      headers: accessIdentityHeaders()
    })
  }
}
