import org.apache.paimon.catalog.CatalogContext;
import org.apache.paimon.catalog.CatalogFactory;
import org.apache.paimon.catalog.Identifier;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.fs.Path;
import org.apache.paimon.schema.Schema;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.types.DataTypes;
class LineSqlPaimonFixture {
    public static void main(String[] args) throws Exception {
        try (var catalog = CatalogFactory.createCatalog(CatalogContext.create(new Path(args[0])))) {
            var table = Identifier.create("db", "t");
            catalog.createDatabase("db", false);
            catalog.createTable(table, Schema.newBuilder().column("id", DataTypes.INT())
                    .column("v", DataTypes.INT()).build(), false);
            var builder = ((FileStoreTable) catalog.getTable(table)).newBatchWriteBuilder();
            for (int id = 1; id <= 2; id++) {
                try (var writer = builder.newWrite(); var commit = builder.newCommit()) {
                    writer.write(GenericRow.of(id, id + 1));
                    commit.commit(writer.prepareCommit());
                }
                if (id == 1) {
                    Thread.sleep(3000);
                }
            }
        }
    }
}
