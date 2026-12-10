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
}
