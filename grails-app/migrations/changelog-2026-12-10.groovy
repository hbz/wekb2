databaseChangeLog = {

    changeSet(author: "djebeniani (generated)", id: "1796910488191-1") {
        addColumn(tableName: "kbart_source") {
            column(name: "ks_url_token", type: "text")
        }
    }

    changeSet(author: "djebeniani (generated)", id: "1796910488191-2") {
        dropForeignKeyConstraint(baseTableName: "kbart_source", constraintName: "fk54modvqamw3cy04famyr2fgah")
    }

    changeSet(author: "djebeniani (generated)", id: "1796910488191-3") {
        dropColumn(columnName: "ks_default_data_format_rv_fk", tableName: "kbart_source")
    }


    changeSet(author: "djebeniani (hand-coded)", id: "1796910488191-4") {
        grailsChange {
            change {
                Integer countUpdate = sql.executeUpdate('''update kbart_source set ks_automatic_updates = false where kbart_source.ks_automatic_updates= true and ks_id in (select pkg_kbart_source_fk from package left join refdata_value rv on rv.rdv_id = package.pkg_status_rv_fk where pkg_kbart_source_fk is not null and rv.rdv_value_en in ('Removed', 'Deleted'));''')

                confirm("set ks_automatic_updates to false of used kbart_source in deleted or removed pkg: ${countUpdate}")
                changeSet.setComments("set ks_automatic_updates of used kbart_source in deleted or removed pkg: ${countUpdate}")
            }
            rollback {}
        }
    }

    changeSet(author: "djebeniani (hand-coded)", id: "1796910488191-5") {
        grailsChange {
            change {
                Integer countUpdate = sql.executeUpdate('''update package set pkg_kbart_source_fk = null where pkg_id in (select pkg_id from package left join refdata_value rv on rv.rdv_id = package.pkg_status_rv_fk where pkg_kbart_source_fk is not null and rv.rdv_value_en in ('Removed', 'Deleted'));''')

                confirm("unlink kbart_source from pkg where pkg deleted or removed: ${countUpdate}")
                changeSet.setComments("unlink kbart_source from pkg where pkg deleted or removed: ${countUpdate}")
            }
            rollback {}
        }
    }

    changeSet(author: "djebeniani (hand-coded)", id: "1796910488191-6") {
        grailsChange {
            change {
                Integer countUpdate = sql.executeUpdate('''delete from curatory_group_kbart_source where cgks_kbart_source_fk in (select ks_id from kbart_source where ks_id not in (select pkg_kbart_source_fk from package left join refdata_value rv on rv.rdv_id = package.pkg_status_rv_fk where pkg_kbart_source_fk is not null));''')

                confirm("delete curatory_group_kbart_source where kbart_source without pkg: ${countUpdate}")
                changeSet.setComments("delete curatory_group_kbart_source where kbart_source without pkg: ${countUpdate}")
            }
            rollback {}
        }
    }

    changeSet(author: "djebeniani (hand-coded)", id: "1796910488191-7") {
        grailsChange {
            change {
                Integer countUpdate = sql.executeUpdate('''delete from kbart_source where ks_id not in (select pkg_kbart_source_fk from package left join refdata_value rv on rv.rdv_id = package.pkg_status_rv_fk where pkg_kbart_source_fk is not null);''')

                confirm("delete kbart_source without pkg: ${countUpdate}")
                changeSet.setComments("delete kbart_source without pkg: ${countUpdate}")
            }
            rollback {}
        }
    }
}
