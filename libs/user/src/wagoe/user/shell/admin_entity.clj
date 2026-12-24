(ns wagoe.user.shell.admin-entity
  "The users entity as this module stores and protects it. The app's
   `admin/users.edn` names it as `:owner` and says what the screen looks like.")

(def users
  "The admin config of the users entity: a login row in auth_users and a
   profile row in users."
  {:table-name :users
   :soft-delete true

   ;; Secrets and internals. The app can hide more, not fewer, but one it
   ;; names in :write-only-fields gets a form input that never shows the value.
   :hide-fields #{:password-hash :mfa-secret :mfa-backup-codes :mfa-backup-codes-used
                  :preferences :deleted-at}

   ;; mfa-enabled is the enrollment flow's to change; tenant-id, login-count
   ;; and last-login are this module's to write.
   :readonly-fields #{:id :mfa-enabled :created-at :updated-at
                      :tenant-id :login-count :last-login}

   ;; Updates and deletes go through the user service, so they are audited,
   ;; end the user's sessions where they should, and keep one admin.
   :writer :user

   ;; Both UPDATEs run in one transaction.
   :split-table-update {:secondary-table  :auth_users
                        :secondary-fields #{:email :active}}

   ;; The generic create writes one table; this page hashes the password and
   ;; writes both.
   :create-redirect-url "/web/users/new"

   ;; This module's pages for a user, as tabs beside the edit page
   :detail-tabs 'wagoe.user.core.rights-ui/detail-tabs

   :query-overrides
   {:from              [[:auth_users :a]]
    :join              [[:users :u] [:= :a.id :u.id]]
    :select            [:a.id :a.email :a.active :a.mfa_enabled
                        :a.created_at :a.updated_at :a.deleted_at
                        :u.name :u.role :u.tenant_id :u.avatar_url
                        :u.login_count :u.last_login
                        :u.notifications_email :u.notifications_push :u.notifications_sms
                        :u.theme :u.language :u.timezone :u.date_format :u.time_format]
    :field-aliases     {:id         :a.id
                        :email      :a.email
                        :active     :a.active
                        :deleted-at :a.deleted_at
                        :created-at :a.created_at
                        :name       :u.name
                        :role       :u.role
                        ;; auth_users has one too, since BOU-995
                        :tenant-id  :u.tenant_id}
    :soft-delete-table :auth_users}})
